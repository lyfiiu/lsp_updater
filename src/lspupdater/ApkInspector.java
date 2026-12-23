package lspupdater;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure-Java APK inspector with zero hidden Android APIs.
 * Extracts packageName, versionCode (including versionCodeMajor), versionName, minSdk,
 * and signing certificate SHA-256 fingerprints from APK Signature Scheme v2/v3/v3.1 and v1 JAR.
 */
public final class ApkInspector {

    public static final class ApkInfo {
        public String packageName = "";
        public long versionCode = -1;
        public String versionName = "";
        public int minSdk = 0;
        public String label = "";
        public int labelResId = 0;
        public Set<String> certSha256 = new LinkedHashSet<>();

        public boolean isValid() {
            return packageName != null && !packageName.isEmpty() && versionCode >= 0;
        }
    }

    private static final long APK_SIG_BLOCK_MAGIC_LO = 0x20676953204b5041L; // "APK Sig "
    private static final long APK_SIG_BLOCK_MAGIC_HI = 0x3234206b636f6c42L; // "Block 42"
    private static final int APK_SIG_V2_ID = 0x7109871a;
    private static final int APK_SIG_V3_ID = 0xf05368c0;
    private static final int APK_SIG_V31_ID = 0x1b93ad61;

    public static ApkInfo inspect(String apkPath) throws Exception {
        ApkInfo info = new ApkInfo();
        try (ZipFile zf = new ZipFile(apkPath)) {
            ZipEntry manifest = zf.getEntry("AndroidManifest.xml");
            if (manifest == null) {
                throw new IOException("AndroidManifest.xml not found in " + apkPath);
            }
            byte[] axml = readAll(zf.getInputStream(manifest));
            parseAxmlManifest(axml, info);

            if ((info.label == null || info.label.isEmpty()) && info.labelResId != 0) {
                ZipEntry arsc = zf.getEntry("resources.arsc");
                if (arsc != null && arsc.getSize() < 16 * 1024 * 1024) {
                    try {
                        byte[] arscBytes = readAll(zf.getInputStream(arsc));
                        String resolved = resolveArscString(arscBytes, info.labelResId);
                        if (resolved != null && !resolved.isEmpty()) {
                            info.label = resolved;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            // Try v2/v3/v3.1 APK Signing Block first (authoritative for Android 7+/11+)
            extractV2V3Certs(apkPath, info.certSha256);

            // Fallback / supplement with v1 JAR META-INF/*.RSA|DSA|EC if v2/v3 empty
            if (info.certSha256.isEmpty()) {
                extractV1Certs(zf, info.certSha256);
            }
        }
        return info;
    }

    /**
     * Lightweight check for whether an APK is an Xposed/LSPosed module (used only as fallback when LSPosed DB is absent).
     */
    public static boolean isXposedModule(String apkPath) {
        try (ZipFile zf = new ZipFile(apkPath)) {
            if (zf.getEntry("assets/xposed_init") != null
                    || zf.getEntry("META-INF/xposed/module.prop") != null) {
                return true;
            }
            ZipEntry manifest = zf.getEntry("AndroidManifest.xml");
            if (manifest == null) return false;
            byte[] axml = readAll(zf.getInputStream(manifest));
            return containsXposedMetadata(axml);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean containsXposedMetadata(byte[] data) {
        if (data == null || data.length < 8) return false;
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if ((bb.getShort(0) & 0xffff) != RES_XML_TYPE) return false;
        int pos = bb.getShort(2) & 0xffff;
        while (pos + 8 <= data.length) {
            int chunkType = bb.getShort(pos) & 0xffff;
            int chunkSize = bb.getInt(pos + 4);
            if (chunkSize < 8 || pos + chunkSize > data.length) break;
            if (chunkType == RES_STRING_POOL_TYPE) {
                String[] strings = parseStringPool(data, pos, chunkSize);
                for (String s : strings) {
                    if ("xposedmodule".equals(s)) return true;
                }
                return false;
            }
            pos += chunkSize;
        }
        return false;
    }

    public static boolean signaturesMatch(Set<String> installed, Set<String> candidate) {
        if (installed == null || candidate == null || installed.isEmpty() || candidate.isEmpty()) {
            return false;
        }
        for (String h : installed) {
            if (candidate.contains(h)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readAll(InputStream is) throws IOException {
        try (InputStream in = is; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    // ==================== AXML Binary Manifest Parser ====================

    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;

    private static final int TYPE_REFERENCE = 0x01;
    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_INT_DEC = 0x10;
    private static final int TYPE_INT_HEX = 0x11;

    private static final int ATTR_VERSION_CODE = 0x0101021b;
    private static final int ATTR_VERSION_NAME = 0x0101021c;
    private static final int ATTR_VERSION_CODE_MAJOR = 0x01010576;
    private static final int ATTR_MIN_SDK = 0x0101020c;
    private static final int ATTR_LABEL = 0x01010001;

    private static void parseAxmlManifest(byte[] data, ApkInfo info) {
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data.length < 8) return;
        int fileType = bb.getShort(0) & 0xffff;
        if (fileType != RES_XML_TYPE) return;

        String[] strings = new String[0];
        int[] resMap = new int[0];
        long vcLow = -1;
        long vcHigh = 0;

        int pos = bb.getShort(2) & 0xffff; // headerSize
        while (pos + 8 <= data.length) {
            int chunkType = bb.getShort(pos) & 0xffff;
            int headerSize = bb.getShort(pos + 2) & 0xffff;
            int chunkSize = bb.getInt(pos + 4);
            if (chunkSize < 8 || pos + chunkSize > data.length) break;

            if (chunkType == RES_STRING_POOL_TYPE) {
                strings = parseStringPool(data, pos, chunkSize);
            } else if (chunkType == RES_XML_RESOURCE_MAP_TYPE) {
                int count = (chunkSize - headerSize) / 4;
                resMap = new int[count];
                for (int i = 0; i < count; i++) {
                    resMap[i] = bb.getInt(pos + headerSize + i * 4);
                }
            } else if (chunkType == RES_XML_START_ELEMENT_TYPE) {
                int nameIdx = bb.getInt(pos + 20);
                String tagName = (nameIdx >= 0 && nameIdx < strings.length) ? strings[nameIdx] : "";
                int attrStart = bb.getShort(pos + 24) & 0xffff;
                int attrSize = bb.getShort(pos + 26) & 0xffff;
                int attrCount = bb.getShort(pos + 28) & 0xffff;
                int attrsBase = pos + 16 + attrStart;

                if ("manifest".equals(tagName) || "uses-sdk".equals(tagName) || "application".equals(tagName)) {
                    for (int i = 0; i < attrCount; i++) {
                        int aPos = attrsBase + i * attrSize;
                        if (aPos + 20 > pos + chunkSize) break;
                        int aNameIdx = bb.getInt(aPos + 4);
                        int aRawValIdx = bb.getInt(aPos + 8);
                        int aValType = bb.get(aPos + 15) & 0xff;
                        int aValData = bb.getInt(aPos + 16);

                        String aName = (aNameIdx >= 0 && aNameIdx < strings.length) ? strings[aNameIdx] : "";
                        int resId = (aNameIdx >= 0 && aNameIdx < resMap.length) ? resMap[aNameIdx] : 0;

                        if ("manifest".equals(tagName)) {
                            if ("package".equals(aName) && resId == 0) {
                                String v = resolveStringAttr(strings, aRawValIdx, aValType, aValData);
                                if (v != null && !v.isEmpty()) info.packageName = v;
                            } else if (resId == ATTR_VERSION_CODE || "versionCode".equals(aName)) {
                                if (aValType == TYPE_INT_DEC || aValType == TYPE_INT_HEX) {
                                    vcLow = aValData & 0xffffffffL;
                                }
                            } else if (resId == ATTR_VERSION_CODE_MAJOR || "versionCodeMajor".equals(aName)) {
                                if (aValType == TYPE_INT_DEC || aValType == TYPE_INT_HEX) {
                                    vcHigh = aValData & 0xffffffffL;
                                }
                            } else if (resId == ATTR_VERSION_NAME || "versionName".equals(aName)) {
                                String v = resolveStringAttr(strings, aRawValIdx, aValType, aValData);
                                if (v != null) info.versionName = v;
                            }
                        } else if ("uses-sdk".equals(tagName)) {
                            if (resId == ATTR_MIN_SDK || "minSdkVersion".equals(aName)) {
                                if (aValType == TYPE_INT_DEC || aValType == TYPE_INT_HEX) {
                                    info.minSdk = aValData;
                                }
                            }
                        } else if ("application".equals(tagName)) {
                            if (resId == ATTR_LABEL || "label".equals(aName)) {
                                if (aValType == TYPE_STRING) {
                                    String v = resolveStringAttr(strings, aRawValIdx, aValType, aValData);
                                    if (v != null && !v.isEmpty()) info.label = v;
                                } else if (aValType == TYPE_REFERENCE && aValData != 0) {
                                    info.labelResId = aValData;
                                }
                            }
                        }
                    }
                }
            }
            pos += chunkSize;
        }

        if (vcLow >= 0) {
            info.versionCode = (vcHigh << 32) | vcLow;
        }
    }

    private static String resolveStringAttr(String[] strings, int rawIdx, int valType, int valData) {
        if (valType == TYPE_STRING && valData >= 0 && valData < strings.length) {
            return strings[valData];
        }
        if (rawIdx >= 0 && rawIdx < strings.length) {
            return strings[rawIdx];
        }
        if (valType == TYPE_INT_DEC || valType == TYPE_INT_HEX) {
            return Integer.toString(valData);
        }
        return null;
    }

    private static String[] parseStringPool(byte[] data, int pos, int chunkSize) {
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int stringCount = bb.getInt(pos + 8);
        int flags = bb.getInt(pos + 16);
        int stringsStart = bb.getInt(pos + 20);
        boolean isUtf8 = (flags & 0x100) != 0;
        int offsetsBase = pos + 28;
        int dataBase = pos + stringsStart;
        String[] result = new String[Math.max(0, stringCount)];

        for (int i = 0; i < stringCount; i++) {
            int offPos = offsetsBase + i * 4;
            if (offPos + 4 > pos + chunkSize) break;
            int sPos = dataBase + bb.getInt(offPos);
            if (sPos < dataBase || sPos >= pos + chunkSize) {
                result[i] = "";
                continue;
            }
            try {
                if (isUtf8) {
                    int p = sPos;
                    // char length (1 or 2 bytes)
                    int b0 = data[p++] & 0xff;
                    if ((b0 & 0x80) != 0) p++;
                    // byte length (1 or 2 bytes)
                    int byteLen = data[p++] & 0xff;
                    if ((byteLen & 0x80) != 0) {
                        byteLen = ((byteLen & 0x7f) << 8) | (data[p++] & 0xff);
                    }
                    if (p + byteLen <= pos + chunkSize) {
                        result[i] = new String(data, p, byteLen, StandardCharsets.UTF_8);
                    } else {
                        result[i] = "";
                    }
                } else {
                    int p = sPos;
                    int charLen = bb.getShort(p) & 0xffff;
                    p += 2;
                    if ((charLen & 0x8000) != 0) {
                        charLen = ((charLen & 0x7fff) << 16) | (bb.getShort(p) & 0xffff);
                        p += 2;
                    }
                    int byteLen = charLen * 2;
                    if (p + byteLen <= pos + chunkSize) {
                        result[i] = new String(data, p, byteLen, StandardCharsets.UTF_16LE);
                    } else {
                        result[i] = "";
                    }
                }
            } catch (Exception e) {
                result[i] = "";
            }
        }
        return result;
    }

    // ==================== resources.arsc String Label Resolver ====================

    private static final int RES_TABLE_TYPE = 0x0002;
    private static final int RES_TABLE_PACKAGE_TYPE = 0x0200;
    private static final int RES_TABLE_TYPE_TYPE = 0x0201;

    private static String resolveArscString(byte[] data, int resId) {
        if (data.length < 12) return null;
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if ((bb.getShort(0) & 0xffff) != RES_TABLE_TYPE) return null;

        int targetPkg = (resId >>> 24) & 0xff;
        int targetType = (resId >>> 16) & 0xff;
        int targetEntry = resId & 0xffff;

        String[] globalPool = null;
        String bestLabel = null;
        int bestScore = -1;

        int pos = bb.getShort(2) & 0xffff;
        while (pos + 8 <= data.length) {
            int type = bb.getShort(pos) & 0xffff;
            int headerSize = bb.getShort(pos + 2) & 0xffff;
            int size = bb.getInt(pos + 4);
            if (size < 8 || pos + size > data.length) break;

            if (type == RES_STRING_POOL_TYPE && globalPool == null) {
                globalPool = parseStringPool(data, pos, size);
            } else if (type == RES_TABLE_PACKAGE_TYPE && globalPool != null) {
                int pkgId = bb.getInt(pos + 8);
                if (pkgId == targetPkg) {
                    int subPos = pos + headerSize;
                    int pkgEnd = pos + size;
                    while (subPos + 8 <= pkgEnd) {
                        int sType = bb.getShort(subPos) & 0xffff;
                        int sHeader = bb.getShort(subPos + 2) & 0xffff;
                        int sSize = bb.getInt(subPos + 4);
                        if (sSize < 8 || subPos + sSize > pkgEnd) break;

                        if (sType == RES_TABLE_TYPE_TYPE) {
                            int typeId = data[subPos + 8] & 0xff;
                            if (typeId == targetType && sHeader >= 20) {
                                int flags = data[subPos + 9] & 0xff;
                                int entryCount = bb.getInt(subPos + 12);
                                int entriesStart = bb.getInt(subPos + 16);
                                boolean isSparse = (flags & 0x01) != 0;
                                boolean isOffset16 = (flags & 0x02) != 0;

                                // Language bytes in ResTable_config (at subPos + 20 + 8 = subPos + 28)
                                int score = 1;
                                if (sHeader >= 32) {
                                    byte l0 = data[subPos + 28];
                                    byte l1 = data[subPos + 29];
                                    if (l0 == 'z' && l1 == 'h') score = 10;
                                    else if (l0 == 0 && l1 == 0) score = 5;
                                    else if (l0 == 'e' && l1 == 'n') score = 3;
                                }

                                if (score > bestScore) {
                                    int entryRelOffset = -1;
                                    int offsetsBase = subPos + sHeader;
                                    if (!isSparse) {
                                        if (targetEntry < entryCount) {
                                            if (isOffset16) {
                                                int op = offsetsBase + targetEntry * 2;
                                                if (op + 2 <= subPos + sSize) {
                                                    int o16 = bb.getShort(op) & 0xffff;
                                                    if (o16 != 0xffff) entryRelOffset = o16 * 4;
                                                }
                                            } else {
                                                int op = offsetsBase + targetEntry * 4;
                                                if (op + 4 <= subPos + sSize) {
                                                    entryRelOffset = bb.getInt(op);
                                                }
                                            }
                                        }
                                    } else {
                                        for (int i = 0; i < entryCount; i++) {
                                            int op = offsetsBase + i * 4;
                                            if (op + 4 > subPos + sSize) break;
                                            int idx = bb.getShort(op) & 0xffff;
                                            if (idx == targetEntry) {
                                                entryRelOffset = (bb.getShort(op + 2) & 0xffff) * 4;
                                                break;
                                            }
                                        }
                                    }

                                    if (entryRelOffset >= 0) {
                                        int ePos = subPos + entriesStart + entryRelOffset;
                                        if (ePos + 16 <= subPos + sSize) {
                                            int eSize = bb.getShort(ePos) & 0xffff;
                                            int eFlags = bb.getShort(ePos + 2) & 0xffff;
                                            boolean isCompact = (eFlags & 0x08) != 0;
                                            if (isCompact) {
                                                int vType = (eFlags >>> 8) & 0xff;
                                                int vData = bb.getInt(ePos + 4);
                                                if (vType == TYPE_STRING && vData >= 0 && vData < globalPool.length) {
                                                    bestLabel = globalPool[vData];
                                                    bestScore = score;
                                                }
                                            } else if ((eFlags & 0x01) == 0 && eSize >= 8 && ePos + eSize + 8 <= subPos + sSize) {
                                                int vPos = ePos + eSize;
                                                int vType = data[vPos + 3] & 0xff;
                                                int vData = bb.getInt(vPos + 4);
                                                if (vType == TYPE_STRING && vData >= 0 && vData < globalPool.length) {
                                                    bestLabel = globalPool[vData];
                                                    bestScore = score;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        subPos += sSize;
                    }
                }
            }
            pos += size;
        }
        return bestLabel;
    }

    // ==================== APK Signature Scheme v2 / v3 / v3.1 ====================

    private static void extractV2V3Certs(String apkPath, Set<String> outSha256) {
        try (RandomAccessFile raf = new RandomAccessFile(apkPath, "r")) {
            long fileLen = raf.length();
            if (fileLen < 22) return;

            // Find ZIP End of Central Directory (EOCD)
            int maxSearch = (int) Math.min(fileLen, 65557);
            byte[] tail = new byte[maxSearch];
            raf.seek(fileLen - maxSearch);
            raf.readFully(tail);

            int eocdOffsetInTail = -1;
            for (int i = maxSearch - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    int commentLen = (tail[i + 20] & 0xff) | ((tail[i + 21] & 0xff) << 8);
                    if (i + 22 + commentLen == maxSearch) {
                        eocdOffsetInTail = i;
                        break;
                    }
                }
            }
            if (eocdOffsetInTail < 0) return;

            ByteBuffer eocd = ByteBuffer.wrap(tail, eocdOffsetInTail, 22).slice().order(ByteOrder.LITTLE_ENDIAN);
            long cdOffset = eocd.getInt(16) & 0xffffffffL;
            if (cdOffset < 32 || cdOffset > fileLen) return;

            // Read 24-byte footer right before Central Directory: [uint64 size][16-byte magic]
            byte[] footer = new byte[24];
            raf.seek(cdOffset - 24);
            raf.readFully(footer);
            ByteBuffer fbb = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN);
            long sizeInFooter = fbb.getLong(0);
            long magicLo = fbb.getLong(8);
            long magicHi = fbb.getLong(16);
            if (magicLo != APK_SIG_BLOCK_MAGIC_LO || magicHi != APK_SIG_BLOCK_MAGIC_HI) {
                return;
            }

            long totalBlockSize = sizeInFooter + 8;
            if (totalBlockSize < 32 || totalBlockSize > cdOffset || totalBlockSize > 16 * 1024 * 1024) {
                return;
            }

            long blockStart = cdOffset - totalBlockSize;
            byte[] block = new byte[(int) totalBlockSize];
            raf.seek(blockStart);
            raf.readFully(block);

            ByteBuffer bb = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN);
            long sizeInHeader = bb.getLong(0);
            if (sizeInHeader != sizeInFooter) return;

            int pos = 8;
            int pairsEnd = block.length - 24;
            while (pos + 12 <= pairsEnd) {
                long pairLen = bb.getLong(pos);
                pos += 8;
                if (pairLen < 4 || pos + pairLen > pairsEnd) break;
                int id = bb.getInt(pos);
                int valStart = pos + 4;
                int valLen = (int) (pairLen - 4);

                if (id == APK_SIG_V2_ID || id == APK_SIG_V3_ID || id == APK_SIG_V31_ID) {
                    parseSignersBlock(block, valStart, valLen, outSha256);
                }
                pos += (int) pairLen;
            }
        } catch (Exception ignored) {
        }
    }

    private static void parseSignersBlock(byte[] data, int offset, int length, Set<String> outSha256) {
        try {
            ByteBuffer bb = ByteBuffer.wrap(data, offset, length).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.remaining() < 4) return;
            int signersLen = bb.getInt();
            if (signersLen <= 0 || signersLen > bb.remaining()) return;
            int signersEnd = bb.position() + signersLen;

            while (bb.position() + 4 <= signersEnd) {
                int signerLen = bb.getInt();
                if (signerLen <= 0 || bb.position() + signerLen > signersEnd) break;
                int signerEnd = bb.position() + signerLen;

                // signed data (length-prefixed)
                if (bb.position() + 4 <= signerEnd) {
                    int signedDataLen = bb.getInt();
                    if (signedDataLen > 0 && bb.position() + signedDataLen <= signerEnd) {
                        int sdEnd = bb.position() + signedDataLen;
                        // 1. digests (skip)
                        if (bb.position() + 4 <= sdEnd) {
                            int digestsLen = bb.getInt();
                            if (digestsLen >= 0 && bb.position() + digestsLen <= sdEnd) {
                                bb.position(bb.position() + digestsLen);
                            } else {
                                bb.position(signerEnd);
                                continue;
                            }
                        }
                        // 2. certificates (length-prefixed sequence of length-prefixed X.509 DER certs)
                        if (bb.position() + 4 <= sdEnd) {
                            int certsLen = bb.getInt();
                            if (certsLen > 0 && bb.position() + certsLen <= sdEnd) {
                                int certsEnd = bb.position() + certsLen;
                                // First cert in signer's chain is the signing certificate
                                if (bb.position() + 4 <= certsEnd) {
                                    int certLen = bb.getInt();
                                    if (certLen > 0 && bb.position() + certLen <= certsEnd) {
                                        byte[] certDer = new byte[certLen];
                                        bb.get(certDer);
                                        outSha256.add(sha256Hex(certDer));
                                    }
                                }
                            }
                        }
                    }
                }
                bb.position(signerEnd);
            }
        } catch (Exception ignored) {
        }
    }

    // ==================== v1 JAR Signature Fallback ====================

    private static void extractV1Certs(ZipFile zf, Set<String> outSha256) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (name.startsWith("META-INF/") && name.indexOf('/', 9) < 0) {
                    String up = name.toUpperCase();
                    if (up.endsWith(".RSA") || up.endsWith(".DSA") || up.endsWith(".EC")) {
                        byte[] bytes = readAll(zf.getInputStream(e));
                        Collection<? extends Certificate> certs = cf.generateCertificates(new ByteArrayInputStream(bytes));
                        for (Certificate c : certs) {
                            outSha256.add(sha256Hex(c.getEncoded()));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}
