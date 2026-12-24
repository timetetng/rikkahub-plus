(function () {
  var ctx = rikka.context;
  rikka.log('ui page loaded pageId=' + (ctx.pageId || ''));

  function set(id, text) {
    var el = document.getElementById(id);
    if (el) el.textContent = text == null ? '' : String(text);
  }

  set('title', ctx.name || 'Plugin UI');
  set('subtitle', (ctx.pluginId || '') + ' v' + (ctx.version || '') + ' · ' + (ctx.theme && ctx.theme.dark ? 'dark' : 'light'));
  set('plugin', ctx.pluginId || '-');
  set('page', ctx.pageId || '-');

  function refresh() {
    try {
      var settings = rikka.settings.all() || {};
      set('greeting', settings.greeting || '-');
      set('testModel', settings.testModel || '默认（当前会话模型）');
      set('note', rikka.storage.get('note') || '（空）');
      var lastFile = rikka.storage.get('lastFile');
      set('lastFile', lastFile && lastFile.fileName ? lastFile.fileName : 'none');
      set('error', '');
    } catch (e) {
      set('error', e.message || String(e));
    }
  }

  document.getElementById('refresh').addEventListener('click', refresh);
  document.getElementById('save').addEventListener('click', function () {
    var value = new Date().toLocaleString();
    rikka.storage.set('note', value);
    rikka.log('ui page note saved: ' + value);
    refresh();
  });
  document.getElementById('notify').addEventListener('click', function () {
    try {
      rikka.notify('来自插件页面的通知', 'Runtime Lab');
      rikka.log('ui page notify sent');
    } catch (e) {
      set('error', e.message || String(e));
    }
  });

  function setAsync(text) {
    set('asyncResult', text);
  }

  document.getElementById('uiFetch').addEventListener('click', function () {
    setAsync('fetching…');
    rikka.fetch({ url: 'https://api.github.com/zen', timeoutMs: 8000 }).then(function (r) {
      setAsync('fetch ' + r.status + ': ' + String(r.bodyText || '').slice(0, 100));
    }).catch(function (e) {
      setAsync('fetch error: ' + (e && e.message || e));
    });
  });

  document.getElementById('uiSave').addEventListener('click', function () {
    setAsync('saving…');
    rikka.files.save({
      name: 'ui-note.txt',
      mime: 'text/plain',
      text: 'from ui page ' + new Date().toISOString() + '\n'
    }).then(function (meta) {
      setAsync('saved ' + meta.fileName + ' (' + meta.size + ' B)');
      refresh();
    }).catch(function (e) {
      setAsync('save error: ' + (e && e.message || e));
    });
  });

  document.getElementById('uiList').addEventListener('click', function () {
    setAsync('listing…');
    rikka.files.list().then(function (res) {
      var files = res.files || [];
      if (!files.length) {
        setAsync('no files');
        return null;
      }
      return rikka.files.read(files[0].id).then(function (data) {
        setAsync('files=' + files.length + ' first=' + data.fileName + ' ' + data.size + 'B base64=' + (data.base64 || '').length);
      });
    }).catch(function (e) {
      setAsync('list/read error: ' + (e && e.message || e));
    });
  });

  refresh();
})();
