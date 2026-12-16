"use strict";
const $ = id => document.getElementById(id);
let state = null;
let toastTimer = null;

function toast(msg) {
  const t = $("toast");
  t.textContent = msg;
  t.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.add("hidden"), 2600);
}

async function api(path, body) {
  const res = await fetch(path, body ? {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  } : undefined);
  const data = await res.json();
  if (data && data.ok === false) {
    throw new Error(data.error || "failed");
  }
  return data;
}

function fmtTime(ms) {
  if (!ms) return "—";
  const d = new Date(ms);
  return d.toLocaleString();
}

function render(s) {
  state = s;
  $("version").textContent = s.version || "";
  const dot = $("statusDot");
  dot.classList.toggle("on", !!s.server_running);
  dot.title = s.server_running ? "server running" : "server stopped";
  $("panelAddr").textContent = (s.panel_addresses || []).join(" ");

  $("mcpEnabled").checked = !!s.mcp_enabled;
  $("mcpStatus").textContent = s.server_running
    ? "running" + (s.last_error ? " · " + s.last_error : "")
    : (s.mcp_enabled ? (s.last_error || "starting…") : "stopped");
  $("mcpAddr").textContent = (s.mcp_addresses || []).join("  ");
  $("token").value = s.token || "";

  const c = s.clients || {};
  $("cliCount").textContent = c.mcp_requests || 0;
  $("cliIp").textContent = c.last_client_ip || "—";
  $("cliTime").textContent = fmtTime(c.last_client_time);

  $("aiEnabled").checked = !!s.velo_ai_enabled;
  if (document.activeElement !== $("baseUrl")) $("baseUrl").value = s.base_url || "";
  if (document.activeElement !== $("apiKey")) $("apiKey").value = s.api_key || "";
  if (document.activeElement !== $("model")) $("model").value = s.model || "";
  $("bubbleOn").checked = !!s.bubble_enabled;
  $("showWork").checked = !!s.show_agent_work;
  $("histCount").textContent = (s.history_messages || 0) + " messages";
}

async function load() {
  try {
    render(await api("/api/settings"));
  } catch (e) {
    toast("load failed: " + e.message);
  }
}

// nav
document.querySelectorAll(".nav-btn").forEach(btn => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".nav-btn").forEach(b => b.classList.toggle("active", b === btn));
    document.querySelectorAll(".page").forEach(p => p.classList.add("hidden"));
    $("page-" + btn.dataset.page).classList.remove("hidden");
  });
});

// MCP page
$("mcpEnabled").addEventListener("change", async ev => {
  const on = ev.target.checked;
  try {
    const s = await api("/api/settings/mcp", { enabled: on });
    render(s);
    toast(on ? "server on" : "server off");
    if (!on) {
      // The server stops itself; this page will die with it. Reload once
      // so the user sees the stopped state when it comes back.
      setTimeout(() => location.reload(), 1600);
    }
  } catch (e) {
    ev.target.checked = !on;
    toast(e.message);
  }
});

$("tokenShow").addEventListener("click", () => {
  const f = $("token");
  const show = f.type === "password";
  f.type = show ? "text" : "password";
  $("tokenShow").textContent = show ? "Hide" : "Show";
});

$("tokenCopy").addEventListener("click", async () => {
  try {
    await navigator.clipboard.writeText("Bearer " + $("token").value);
    toast("copied");
  } catch (e) {
    $("token").select();
    toast("select and copy manually");
  }
});

$("tokenRegen").addEventListener("click", async () => {
  if (!confirm("Regenerate token? The old token stops working.")) return;
  try {
    render(await api("/api/settings/mcp/regenerate", {}));
    toast("new token");
  } catch (e) {
    toast(e.message);
  }
});

// Velo-AI page
$("aiEnabled").addEventListener("change", async ev => {
  try {
    render(await api("/api/settings/veloai", { enabled: ev.target.checked }));
    toast(ev.target.checked ? "Velo-AI on" : "Velo-AI off");
  } catch (e) {
    ev.target.checked = !ev.target.checked;
    toast(e.message);
  }
});

$("keyShow").addEventListener("click", () => {
  const f = $("apiKey");
  const show = f.type === "password";
  f.type = show ? "text" : "password";
  $("keyShow").textContent = show ? "Hide" : "Show";
});

$("aiSave").addEventListener("click", async () => {
  try {
    render(await api("/api/settings/veloai", {
      base_url: $("baseUrl").value.trim(),
      api_key: $("apiKey").value.trim(),
      model: $("model").value.trim()
    }));
    toast("saved");
  } catch (e) {
    toast(e.message);
  }
});

$("bubbleOn").addEventListener("change", async ev => {
  try {
    render(await api("/api/settings/veloai", { bubble_enabled: ev.target.checked }));
  } catch (e) {
    ev.target.checked = !ev.target.checked;
    toast(e.message);
  }
});

$("showWork").addEventListener("change", async ev => {
  try {
    render(await api("/api/settings/veloai", { show_agent_work: ev.target.checked }));
  } catch (e) {
    ev.target.checked = !ev.target.checked;
    toast(e.message);
  }
});

$("compactBtn").addEventListener("click", async () => {
  try {
    const r = await api("/api/settings/veloai/memory", { action: "compact" });
    $("histCount").textContent = (r.history_messages || 0) + " messages";
    toast(r.ok ? "compact queued" : (r.error || "failed"));
  } catch (e) {
    toast(e.message);
  }
});

$("clearBtn").addEventListener("click", async () => {
  if (!confirm("Clear all Velo-AI memory?")) return;
  try {
    const r = await api("/api/settings/veloai/memory", { action: "clear" });
    $("histCount").textContent = (r.history_messages || 0) + " messages";
    toast("cleared");
  } catch (e) {
    toast(e.message);
  }
});

load();
