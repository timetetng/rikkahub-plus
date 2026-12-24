(function () {
  var tool = rikka.tool;
  var parts = (tool && tool.output) || [];
  var texts = [];
  for (var i = 0; i < parts.length; i++) {
    var part = parts[i];
    if (part && part.type === 'text' && typeof part.text === 'string') texts.push(part.text);
  }
  var data = {};
  try {
    data = JSON.parse(texts.join('\n') || '{}');
  } catch (e) {
    var err = document.getElementById('error');
    if (err) err.textContent = '解析失败: ' + (e.message || e);
  }

  function set(id, text) {
    var el = document.getElementById(id);
    if (el) el.textContent = text == null ? '-' : String(text);
  }

  set('tool', tool ? tool.toolName : 'no tool');
  var counts = data.counts || {};
  var total = 0;
  for (var key in counts) {
    var n = Number(counts[key]);
    if (isFinite(n)) total += n;
  }
  set('events', String(total));
  set('note', data.note == null || data.note === '' ? '（空）' : data.note);
  set('config', data.config || '-');
  rikka.log('stats-card loaded events=' + total);
  rikka.resize(total > 20 ? 176 : 164);
})();
