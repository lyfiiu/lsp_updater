(() => {
  "use strict";

  const EXEC_ENV = {};
  const CLI = "/data/adb/modules/lsp_updater/bin/lsp-updater";

  let cbSeq = 0;
  let appData = null;
  let currentFilter = "all";
  let searchQuery = "";
  let busy = false;
  let toastTimer = null;
  let editingPkg = "";

  const $ = (id) => document.getElementById(id);

  function ksuExec(cmd) {
    return new Promise((resolve, reject) => {
      if (typeof window.ksu === "undefined" || typeof window.ksu.exec !== "function") {
        reject(new Error("请在 KernelSU 管理器 WebUI 中打开"));
        return;
      }
      const cb = `lspu_cb_${Date.now()}_${cbSeq++}`;
      window[cb] = (errno, stdout, stderr) => {
        delete window[cb];
        resolve({ errno, stdout: stdout || "", stderr: stderr || "" });
      };
      try {
        window.ksu.exec(cmd, JSON.stringify(EXEC_ENV), cb);
      } catch (err) {
        delete window[cb];
        reject(err);
      }
    });
  }

  function toBase64Utf8(str) {
    const bytes = new TextEncoder().encode(str);
    let bin = "";
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }

  function shellQuote(arg) {
    return "'" + String(arg).replace(/'/g, "'\\''") + "'";
  }

  async function runCli(args) {
    const cmd = [CLI, ...args.map(shellQuote)].join(" ");
    const res = await ksuExec(cmd);
    const raw = res.stdout.trim();
    if (!raw) {
      throw new Error(res.stderr.trim() || `命令执行失败 (errno=${res.errno})`);
    }
    const jsonLine = raw.startsWith("{") ? raw : raw.slice(raw.indexOf("{"));
    const data = JSON.parse(jsonLine);
    if (data && data.ok === false) {
      throw new Error(data.error === "BUSY" ? "已有检查或更新任务正在运行，请稍候" : (data.error || "操作失败"));
    }
    return data;
  }

  function showToast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add("hidden"), 2800);
  }

  function setBusy(flag, label) {
    busy = flag;
    for (const id of ["btn-check", "btn-update-all", "btn-run-auto", "btn-save-cfg", "btn-test-notify", "btn-restart-daemon"]) {
      const b = $(id);
      if (b) b.disabled = flag;
    }
    if (flag && label) {
      $("subtitle").textContent = label;
    }
  }

  function formatRelTime(tsSec, nowSec) {
    if (!tsSec || tsSec <= 0) return "尚未检查";
    const diff = Math.max(0, (nowSec || Math.floor(Date.now() / 1000)) - tsSec);
    if (diff < 60) return "刚刚";
    if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`;
    if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`;
    return `${Math.floor(diff / 86400)} 天前`;
  }

  function statusMeta(mod) {
    if (mod.pinned) return { text: "已跳过", cls: "pill-neutral", rank: 5 };
    switch (mod.status) {
      case "UPDATE_AVAILABLE": return { text: "有新版", cls: "pill-accent", rank: 0 };
      case "SIG_MISMATCH": return { text: "签名不符", cls: "pill-danger", rank: 1 };
      case "ERROR": return { text: "检查失败", cls: "pill-danger", rank: 2 };
      case "UP_TO_DATE": return { text: "最新", cls: "pill-ok", rank: 3 };
      case "LOCAL_NEWER": return { text: "本地更新", cls: "pill-ok", rank: 3 };
      case "NO_RELEASE": return { text: "无正式版", cls: "pill-warn", rank: 4 };
      case "NOT_FOUND": return { text: "未收录", cls: "pill-neutral", rank: 6 };
      default: return { text: "待检查", cls: "pill-neutral", rank: 4 };
    }
  }

  function renderAll(data) {
    appData = data;
    const cfg = data.config || {};
    const state = data.state || {};
    const mods = Array.isArray(state.modules) ? state.modules : [];
    const updates = mods.filter((m) => m.status === "UPDATE_AVAILABLE");

    // Topbar
    const netText = data.network_status === 2 ? "Wi-Fi" : (data.network_status === 1 ? "移动数据" : "离线");
    $("subtitle").textContent = `Android API ${data.device_sdk || "?"} · 网络：${netText} · ${cfg.auto_update ? "自动更新已开启" : "自动更新已暂停"}`;

    const dp = $("daemon-pill");
    if (data.daemon_running) {
      dp.textContent = "守护运行中";
      dp.className = "pill pill-ok";
    } else {
      dp.textContent = "守护未启动";
      dp.className = "pill pill-warn";
    }

    // Pending Soft-Reboot Banner
    const pending = Array.isArray(state.pending_reboot_modules) ? state.pending_reboot_modules : [];
    if (pending.length > 0) {
      $("reboot-banner-text").textContent = "已更新：" + pending.join("、");
      $("reboot-banner").classList.remove("hidden");
    } else {
      $("reboot-banner").classList.add("hidden");
    }

    // Stats
    $("stat-total").textContent = String(mods.length);
    $("stat-updates").textContent = String(updates.length);
    $("stat-lastcheck").textContent = formatRelTime(state.last_check_ts, data.now_ts);
    $("stat-interval").textContent = cfg.auto_update ? `每 ${cfg.interval_hours || 6} 小时` : "已暂停";

    // Filter chip counts
    const chips = $("filter-row").querySelectorAll(".chip");
    const counts = {
      all: mods.length,
      updates: updates.length,
      enabled: mods.filter((m) => m.enabled).length,
      pinned: mods.filter((m) => m.pinned).length,
      untracked: mods.filter((m) => m.status === "NOT_FOUND" || m.status === "NO_RELEASE").length
    };
    const labels = { all: "全部", updates: "可更新", enabled: "已启用", pinned: "已跳过", untracked: "未收录" };
    chips.forEach((c) => {
      const f = c.dataset.filter;
      c.textContent = `${labels[f]} (${counts[f] ?? 0})`;
    });

    // Update-All button state
    const eligibleCount = updates.filter((m) => !m.pinned).length;
    $("btn-update-all").textContent = eligibleCount > 0 ? `更新全部 (${eligibleCount})` : "更新全部";

    renderModuleList(mods);
    renderSettings(cfg);
    renderHistory(data.history || []);
  }

  function renderModuleList(mods) {
    const container = $("module-list");
    container.textContent = "";

    const q = searchQuery.trim().toLowerCase();
    const filtered = mods.filter((m) => {
      if (currentFilter === "updates" && m.status !== "UPDATE_AVAILABLE") return false;
      if (currentFilter === "enabled" && !m.enabled) return false;
      if (currentFilter === "pinned" && !m.pinned) return false;
      if (currentFilter === "untracked" && m.status !== "NOT_FOUND" && m.status !== "NO_RELEASE") return false;
      if (q) {
        const hay = `${m.label || ""} ${m.package || ""}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });

    filtered.sort((a, b) => {
      const ra = statusMeta(a).rank;
      const rb = statusMeta(b).rank;
      if (ra !== rb) return ra - rb;
      if (a.enabled !== b.enabled) return a.enabled ? -1 : 1;
      return (a.label || a.package).localeCompare(b.label || b.package, "zh-CN");
    });

    if (filtered.length === 0) {
      const empty = document.createElement("div");
      empty.className = "empty-state";
      empty.textContent = "当前筛选条件下没有模块";
      container.appendChild(empty);
      return;
    }

    for (const m of filtered) {
      const sm = statusMeta(m);
      const card = document.createElement("article");
      card.className = "mod-card" + (m.status === "UPDATE_AVAILABLE" && !m.pinned ? " has-update" : "");

      // Header
      const head = document.createElement("div");
      head.className = "mod-head";

      const titleWrap = document.createElement("div");
      titleWrap.className = "mod-title-wrap";

      const nameEl = document.createElement("div");
      nameEl.className = "mod-name";
      nameEl.textContent = m.label || m.package;

      const pkgEl = document.createElement("div");
      pkgEl.className = "mod-pkg";
      pkgEl.textContent = m.package;

      titleWrap.appendChild(nameEl);
      titleWrap.appendChild(pkgEl);

      const stPill = document.createElement("span");
      stPill.className = "pill " + sm.cls;
      stPill.textContent = sm.text;

      head.appendChild(titleWrap);
      head.appendChild(stPill);
      card.appendChild(head);

      // Badges
      const badges = document.createElement("div");
      badges.className = "mod-badges";

      const enPill = document.createElement("span");
      enPill.className = "pill " + (m.enabled ? "pill-ok" : "pill-neutral");
      enPill.textContent = m.enabled ? "已启用" : "已停用";
      badges.appendChild(enPill);

      if (m.has_system_scope) {
        const sysPill = document.createElement("span");
        sysPill.className = "pill pill-warn";
        sysPill.textContent = "system 作用域";
        badges.appendChild(sysPill);
      }
      if (m.custom_source) {
        const csPill = document.createElement("span");
        csPill.className = "pill pill-accent";
        csPill.textContent = "自定义源";
        badges.appendChild(csPill);
      }
      card.appendChild(badges);

      // Version row
      const ver = document.createElement("div");
      ver.className = "mod-ver";

      const left = document.createElement("span");
      const localTxt = `${m.local_vn || "?"} (${m.local_vc ?? "?"})`;
      left.appendChild(document.createTextNode("当前: " + localTxt));
      if (m.remote_vn) {
        const arrow = document.createElement("span");
        arrow.className = "ver-arrow";
        arrow.textContent = "  →  " + m.remote_vn + (m.remote_vc >= 0 ? ` (${m.remote_vc})` : "");
        left.appendChild(arrow);
      }
      ver.appendChild(left);

      if (m.published_at) {
        const dt = document.createElement("span");
        dt.style.color = "var(--text-2)";
        dt.textContent = m.published_at;
        ver.appendChild(dt);
      }
      card.appendChild(ver);

      // Source metadata
      const meta = document.createElement("div");
      meta.className = "mod-meta";
      meta.textContent = `源：${m.source || "auto"}` + (m.sig_short ? ` · 签名：${m.sig_short}…` : "");
      card.appendChild(meta);

      if (m.error) {
        const err = document.createElement("div");
        err.className = "mod-err";
        err.textContent = "提示：" + m.error;
        card.appendChild(err);
      }

      // Actions
      const acts = document.createElement("div");
      acts.className = "mod-actions";

      if (m.status === "UPDATE_AVAILABLE") {
        const upBtn = document.createElement("button");
        upBtn.type = "button";
        upBtn.className = "btn-mini btn-mini-primary";
        upBtn.textContent = "立即更新";
        upBtn.addEventListener("click", () => handleUpdate(m.package, m.label || m.package));
        acts.appendChild(upBtn);
      }

      const pinBtn = document.createElement("button");
      pinBtn.type = "button";
      pinBtn.className = "btn-mini";
      pinBtn.textContent = m.pinned ? "取消跳过" : "跳过自动更新";
      pinBtn.addEventListener("click", () => handlePin(m.package, !m.pinned));
      acts.appendChild(pinBtn);

      const srcBtn = document.createElement("button");
      srcBtn.type = "button";
      srcBtn.className = "btn-mini";
      srcBtn.textContent = "配置源";
      srcBtn.addEventListener("click", () => openSourceDialog(m));
      acts.appendChild(srcBtn);

      card.appendChild(acts);
      container.appendChild(card);
    }
  }

  function renderSettings(cfg) {
    $("cfg-auto-update").checked = cfg.auto_update !== false;
    $("cfg-auto-system").checked = cfg.auto_update_system_scope !== false;
    $("cfg-enabled-only").checked = cfg.enabled_only !== false;
    $("cfg-wifi-only").checked = Boolean(cfg.wifi_only);
    $("cfg-verify-sig").checked = cfg.verify_signature !== false;
    $("cfg-prerelease").checked = Boolean(cfg.allow_prerelease);
    $("cfg-notify-update").checked = cfg.notify_on_update !== false;
    $("cfg-interval").value = String(cfg.interval_hours || 6);
    $("cfg-proxy").value = cfg.github_proxy || "";
  }

  function renderHistory(history) {
    const box = $("history-list");
    box.textContent = "";
    if (!history || history.length === 0) {
      const e = document.createElement("div");
      e.className = "empty-state";
      e.textContent = "暂无更新记录";
      box.appendChild(e);
      return;
    }
    for (const h of history.slice(0, 40)) {
      const item = document.createElement("div");
      item.className = "hist-item";

      const top = document.createElement("div");
      top.className = "hist-top";

      const name = document.createElement("span");
      name.textContent = `${h.label || h.package}  ${h.from || ""} → ${h.to || ""}`;

      const badge = document.createElement("span");
      badge.className = "pill " + (h.result === "SUCCESS" ? "pill-ok" : "pill-danger");
      badge.textContent = h.result === "SUCCESS" ? "成功" : "失败";

      top.appendChild(name);
      top.appendChild(badge);
      item.appendChild(top);

      const detail = document.createElement("div");
      detail.className = "hist-detail";
      detail.textContent = `${h.time || ""} · ${h.detail || ""}`;
      item.appendChild(detail);

      box.appendChild(item);
    }
  }

  async function loadStatus() {
    try {
      const data = await runCli(["status"]);
      renderAll(data);
    } catch (e) {
      $("subtitle").textContent = "加载失败：" + e.message;
      showToast(e.message);
    }
  }

  async function loadLogs() {
    try {
      const data = await runCli(["logs", "180"]);
      $("log-box").textContent = (data.logs && data.logs.trim()) ? data.logs : "暂无日志";
      if (data.history) renderHistory(data.history);
    } catch (e) {
      showToast("读取日志失败：" + e.message);
    }
  }

  async function handleCheck() {
    if (busy) return;
    setBusy(true, "正在并发扫描全部 LSPosed 模块…");
    try {
      const data = await runCli(["check"]);
      renderAll(data);
      showToast(`检查完成，发现 ${data.updates_available || 0} 个可更新模块`);
    } catch (e) {
      showToast("检查失败：" + e.message);
    } finally {
      setBusy(false);
      if (appData) renderAll(appData);
    }
  }

  async function handleUpdate(target, label) {
    if (busy) return;
    if (target === "all") {
      await handleUpdateAllSequential();
      return;
    }
    setBusy(true, `正在更新 ${label}…`);
    try {
      const data = await runCli(["update", target]);
      renderAll(data);
      const u = data.updated_count || 0;
      const f = data.failed_count || 0;
      if (u > 0 && f === 0) {
        showToast(data.needs_soft_reboot ? `已更新 ${label}（含 system 作用域，请手动软重启）` : `已成功更新 ${label}`);
      } else if (f > 0) {
        showToast(`${label} 更新失败，请查看卡片提示或日志`);
      } else {
        showToast("当前没有需要安装的更新");
      }
    } catch (e) {
      showToast("更新失败：" + e.message);
    } finally {
      setBusy(false);
      if (appData) renderAll(appData);
    }
  }

  async function handleUpdateAllSequential() {
    const mods = (appData && appData.state && Array.isArray(appData.state.modules)) ? appData.state.modules : [];
    const queue = mods.filter((m) => m.status === "UPDATE_AVAILABLE" && !m.pinned);
    if (queue.length === 0) {
      showToast("当前没有可更新模块");
      return;
    }

    let okCount = 0;
    let failCount = 0;
    let anySys = false;

    setBusy(true, `准备依次更新 ${queue.length} 个模块…`);
    try {
      for (let i = 0; i < queue.length; i++) {
        const m = queue[i];
        const name = m.label || m.package;
        $("subtitle").textContent = `正在更新 (${i + 1}/${queue.length})：${name}…`;
        try {
          const data = await runCli(["update", m.package]);
          renderAll(data);
          okCount += data.updated_count || 0;
          failCount += data.failed_count || 0;
          if (data.needs_soft_reboot) anySys = true;
        } catch (err) {
          failCount++;
          showToast(`${name} 失败：${err.message}`);
        }
      }
      if (okCount > 0 && failCount === 0) {
        showToast(anySys ? `全部完成：已更新 ${okCount} 个（含 system 作用域，请手动软重启）` : `全部完成：已更新 ${okCount} 个模块`);
      } else if (okCount > 0 && failCount > 0) {
        showToast(`批量完成：成功 ${okCount} 个，失败 ${failCount} 个，请查看日志`);
      } else {
        showToast(`批量更新失败 (${failCount} 个)，请查看日志`);
      }
    } finally {
      setBusy(false);
      await loadStatus();
    }
  }

  async function handleRunAuto() {
    if (busy) return;
    setBusy(true, "正在扫描可更新模块…");
    try {
      const checked = await runCli(["check"]);
      renderAll(checked);
      const cfg = checked.config || {};
      const mods = (checked.state && Array.isArray(checked.state.modules)) ? checked.state.modules : [];
      const queue = mods.filter((m) => {
        if (m.status !== "UPDATE_AVAILABLE" || m.pinned) return false;
        if (cfg.enabled_only !== false && !m.enabled) return false;
        if (m.has_system_scope && cfg.auto_update_system_scope === false) return false;
        return true;
      });
      if (queue.length === 0) {
        showToast("所有符合条件的模块均为最新版本");
        return;
      }
      let okCount = 0;
      let failCount = 0;
      for (let i = 0; i < queue.length; i++) {
        const m = queue[i];
        const name = m.label || m.package;
        $("subtitle").textContent = `自动更新 (${i + 1}/${queue.length})：${name}…`;
        try {
          const data = await runCli(["update", m.package]);
          renderAll(data);
          okCount += data.updated_count || 0;
          failCount += data.failed_count || 0;
        } catch (err) {
          failCount++;
        }
      }
      showToast(`自动更新完成：成功 ${okCount} 个，失败 ${failCount} 个`);
    } catch (e) {
      showToast("自动更新失败：" + e.message);
    } finally {
      setBusy(false);
      await loadStatus();
    }
  }

  async function handlePin(pkg, pin) {
    try {
      await runCli(["pin", pkg, pin ? "on" : "off"]);
      showToast(pin ? "已加入跳过列表" : "已恢复自动更新");
      await loadStatus();
    } catch (e) {
      showToast("操作失败：" + e.message);
    }
  }

  function openSourceDialog(mod) {
    editingPkg = mod.package;
    $("source-modal-pkg").textContent = `${mod.label || mod.package} (${mod.package})`;
    $("source-input").value = mod.custom_source || "";
    $("source-dialog").showModal();
  }

  async function saveSource(spec) {
    if (!editingPkg) return;
    try {
      await runCli(["source", editingPkg, spec || "auto"]);
      $("source-dialog").close();
      showToast("更新源已保存，点击「立即检查」即可生效");
      await loadStatus();
    } catch (e) {
      showToast("保存失败：" + e.message);
    }
  }

  async function handleSaveConfig() {
    if (busy) return;
    setBusy(true, "正在保存设置…");
    try {
      const payload = {
        auto_update: $("cfg-auto-update").checked,
        auto_update_system_scope: $("cfg-auto-system").checked,
        enabled_only: $("cfg-enabled-only").checked,
        wifi_only: $("cfg-wifi-only").checked,
        verify_signature: $("cfg-verify-sig").checked,
        allow_prerelease: $("cfg-prerelease").checked,
        notify_on_update: $("cfg-notify-update").checked,
        interval_hours: parseInt($("cfg-interval").value, 10) || 6,
        github_proxy: $("cfg-proxy").value.trim()
      };
      await runCli(["config-set", toBase64Utf8(JSON.stringify(payload))]);
      showToast("设置已保存，后台守护自动生效");
      await loadStatus();
    } catch (e) {
      showToast("保存失败：" + e.message);
    } finally {
      setBusy(false);
      if (appData) renderAll(appData);
    }
  }

  async function handleTestNotify() {
    try {
      await runCli(["test-notify"]);
      showToast("已发送测试通知，请下拉通知栏查看");
    } catch (e) {
      showToast("发送失败：" + e.message);
    }
  }

  async function handleRestartDaemon() {
    try {
      await ksuExec("nohup /data/adb/modules/lsp_updater/bin/lsp-updaterd >/dev/null 2>&1 &");
      setTimeout(async () => {
        await loadStatus();
        showToast("已重新启动后台定时守护");
      }, 900);
    } catch (e) {
      showToast("重启守护失败：" + e.message);
    }
  }

  // Event bindings
  document.querySelectorAll(".nav-item").forEach((btn) => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.tab;
      document.querySelectorAll(".nav-item").forEach((b) => b.classList.toggle("active", b === btn));
      document.querySelectorAll(".tab-panel").forEach((p) => p.classList.toggle("active", p.id === "tab-" + target));
      if (target === "logs") loadLogs();
    });
  });

  $("filter-row").addEventListener("click", (e) => {
    const chip = e.target.closest(".chip");
    if (!chip) return;
    currentFilter = chip.dataset.filter;
    $("filter-row").querySelectorAll(".chip").forEach((c) => c.classList.toggle("active", c === chip));
    if (appData && appData.state) renderModuleList(appData.state.modules || []);
  });

  $("search-input").addEventListener("input", (e) => {
    searchQuery = e.target.value;
    if (appData && appData.state) renderModuleList(appData.state.modules || []);
  });

  $("btn-check").addEventListener("click", handleCheck);
  $("btn-update-all").addEventListener("click", () => handleUpdate("all", "全部可更新模块"));
  $("btn-run-auto").addEventListener("click", handleRunAuto);
  $("btn-save-cfg").addEventListener("click", handleSaveConfig);
  $("btn-test-notify").addEventListener("click", handleTestNotify);
  $("btn-restart-daemon").addEventListener("click", handleRestartDaemon);
  $("btn-refresh-logs").addEventListener("click", loadLogs);
  $("btn-clear-logs").addEventListener("click", async () => {
    await runCli(["clear-logs"]);
    await loadLogs();
    showToast("日志已清空");
  });

  $("source-form").addEventListener("submit", (e) => {
    e.preventDefault();
    saveSource($("source-input").value.trim());
  });
  $("btn-source-cancel").addEventListener("click", () => $("source-dialog").close());
  $("btn-source-reset").addEventListener("click", () => saveSource("auto"));

  // Initial load
  loadStatus();
})();
