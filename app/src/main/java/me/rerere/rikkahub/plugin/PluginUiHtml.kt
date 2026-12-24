package me.rerere.rikkahub.plugin

/**
 * 注入到插件 HTML 里的 bootstrap：基础样式 + window.rikka（同步桥）。
 * 只拦截插件 HTML 使用；CSS 变量由插件桥 context.theme 填 Material 颜色。
 */
internal object PluginUiHtml {
    private const val BOOTSTRAP_TAG = """<style>
:root{--rikka-surface:#ffffff;--rikka-surface-container:#f3edf7;--rikka-surface-container-high:#ece6f0;--rikka-on-surface:#1d1b20;--rikka-on-surface-variant:#49454f;--rikka-primary:#6750a4;--rikka-primary-container:#eaddff;--rikka-on-primary-container:#21005d;--rikka-outline:#79747e;--rikka-error:#b3261e;color-scheme:light}
html[data-rikka-theme="dark"]{--rikka-surface:#141218;--rikka-surface-container:#211f26;--rikka-surface-container-high:#2b2930;--rikka-on-surface:#e6e0e9;--rikka-on-surface-variant:#cac4d0;--rikka-primary:#d0bcff;--rikka-primary-container:#4f378b;--rikka-on-primary-container:#eaddff;--rikka-outline:#938f99;--rikka-error:#f2b8b5;color-scheme:dark}
html,body{margin:0;padding:0;background:transparent;color:var(--rikka-on-surface);font-family:system-ui,-apple-system,"Segoe UI",Roboto,"Noto Sans SC",sans-serif;font-size:14px;line-height:1.45;-webkit-text-size-adjust:100%}
*,*::before,*::after{box-sizing:border-box}
</style><script>
(function () {
  var host = window.__RikkaHost;
  if (!host || window.rikka) return;
  function call(method, args) {
    var raw = host.call(method, JSON.stringify(args || {}));
    var res = JSON.parse(raw);
    if (!res || res.ok !== true) throw new Error((res && res.error) || ('rikka.' + method + ' failed'));
    return res.value;
  }
  var uiResolvers = {};
  function callAsync(method, args) {
    return new Promise(function (resolve, reject) {
      var raw;
      try { raw = host.call(method, JSON.stringify(args || {})); }
      catch (e) { reject(e); return; }
      var res = JSON.parse(raw);
      if (!res || res.ok !== true) { reject(new Error((res && res.error) || ('rikka.' + method + ' failed'))); return; }
      if (!res.async || !res.id) { resolve(res.value); return; }
      uiResolvers[res.id] = { resolve: resolve, reject: reject };
    });
  }
  window.__rikkaUiResolve = function (id, ok, payload) {
    var r = uiResolvers[id];
    if (!r) return;
    delete uiResolvers[id];
    if (ok) {
      var value = payload;
      if (typeof payload === 'string' && payload) {
        try { value = JSON.parse(payload); } catch (e) {}
      }
      r.resolve(value);
    } else {
      r.reject(new Error(String(payload || 'request failed')));
    }
  };
  var root = document.documentElement;
  var ctx = call('context', {});
  var theme = (ctx && ctx.theme) ? ctx.theme : {};
  if (root) {
    root.setAttribute('data-rikka-theme', theme.dark ? 'dark' : 'light');
    var vars = {
      surface: '--rikka-surface',
      surfaceContainer: '--rikka-surface-container',
      surfaceContainerHigh: '--rikka-surface-container-high',
      onSurface: '--rikka-on-surface',
      onSurfaceVariant: '--rikka-on-surface-variant',
      primary: '--rikka-primary',
      primaryContainer: '--rikka-primary-container',
      onPrimaryContainer: '--rikka-on-primary-container',
      outline: '--rikka-outline',
      error: '--rikka-error'
    };
    for (var key in vars) {
      if (typeof theme[key] === 'string') root.style.setProperty(vars[key], theme[key]);
    }
  }
  var rikka = {
    context: ctx,
    storage: {
      get: function (key) { return call('storage.get', { key: String(key) }); },
      set: function (key, value) { return call('storage.set', { key: String(key), value: value === undefined ? null : value }); },
      remove: function (key) { return call('storage.remove', { key: String(key) }); }
    },
    settings: {
      get: function (key) { return call('settings.get', { key: String(key) }); },
      all: function () { return call('settings.all', {}); }
    },
    notify: function (text, title) {
      return call('notify', { text: String(text), title: title == null ? null : String(title) });
    },
    log: function (message) {
      try { call('log', { message: String(message) }); } catch (e) {}
    },
    resize: function (height) { return call('resize', { height: Number(height) }); },
    openUrl: function (url) { return call('openUrl', { url: String(url) }); },
    fetch: function (request) { return callAsync('fetch', request || {}); },
    readAttachment: function (url) { return callAsync('attachment.read', { url: String(url) }); },
    files: {
      save: function (request) { return callAsync('files.save', request || {}); },
      list: function () { return callAsync('files.list', {}); },
      read: function (id) { return callAsync('files.read', { id: String(id) }); }
    },
    tool: null
  };
  try { rikka.tool = call('tool.data', {}); } catch (e) { rikka.tool = null; }
  window.rikka = rikka;
  window.addEventListener('error', function (e) {
    try {
      call('log', { message: 'JS error: ' + (e.message || 'unknown') + ' @' + (e.filename || '') + ':' + (e.lineno || 0) });
    } catch (ignored) {}
  });
  window.addEventListener('unhandledrejection', function (e) {
    try { call('log', { message: 'JS rejection: ' + String(e.reason) }); } catch (ignored) {}
  });
})();
</script>"""

    fun inject(html: String): String {
        val match = Regex("(?i)<head[^>]*>").find(html) ?: return "$BOOTSTRAP_TAG\n$html"
        val insertAt = match.range.last + 1
        return html.substring(0, insertAt) + "\n" + BOOTSTRAP_TAG + "\n" + html.substring(insertAt)
    }
}
