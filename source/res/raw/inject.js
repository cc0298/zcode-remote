(function () {
  // 由 ZCode 外壳注入。下面 payload 那一行的占位符会被替换成 { mode, files: [{ name, type, b64 }] }
  // mode: probe（只看网页里有没有能接收图片的地方）| auto | input | paste | drop
  var payload = __PAYLOAD__;
  var mode = payload.mode;

  function opt(extra) {
    var o = { bubbles: true, cancelable: true, composed: true };
    for (var key in extra) if (Object.prototype.hasOwnProperty.call(extra, key)) o[key] = extra[key];
    return o;
  }

  // dispatchEvent 返回 false = 网页调用了 preventDefault，也就是"这个事件我处理了"。
  // viaPaste / viaDrop 因此返回"网页是否处理了"：true = 处理了。
  function fire(el, ev) {
    return el.dispatchEvent(ev);
  }

  function visible(el) {
    if (!el || el.disabled) return false;
    var r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  }

  // 网页自己带的文件选择框（<input type=file>），按"收不收图片"打分
  function pickInput() {
    var list = document.querySelectorAll('input[type=file]');
    var best = null, bestScore = 0;
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (el.disabled) continue;
      var a = (el.getAttribute('accept') || '').toLowerCase();
      var s = 0;
      if (!a || a === '*/*') s = 1;
      else if (a.indexOf('image') >= 0) s = 3;
      else if (/\.(jpe?g|png|webp|gif|bmp|heic|heif)(\s|,|$)/.test(a)) s = 2;
      if (payload.files && payload.files.length > 1 && !el.multiple) s -= 0.5;
      if (s > bestScore) { best = el; bestScore = s; }
    }
    return best;
  }

  // 输入框：优先正获得焦点的那个，否则取页面上最后一个可见的（一般就是底下的聊天输入框）
  function pickEditable() {
    var ae = document.activeElement;
    if (ae && (ae.tagName === 'TEXTAREA' || ae.isContentEditable) && visible(ae)) return ae;
    var list = document.querySelectorAll('textarea, [contenteditable=""], [contenteditable="true"], [role="textbox"]');
    var found = null;
    for (var i = 0; i < list.length; i++) {
      if (visible(list[i])) found = list[i];
    }
    return found;
  }

  if (mode === 'probe') {
    if (pickInput()) return 'yes:input';
    return pickEditable() ? 'yes:editor' : 'no';
  }

  // 把 base64 还原成网页认识的 File 对象，装进一个 DataTransfer（相当于"剪贴板/拖拽中的一批文件"）
  function toFile(f) {
    var bin = atob(f.b64), n = bin.length, u = new Uint8Array(n);
    for (var i = 0; i < n; i++) u[i] = bin.charCodeAt(i);
    return new File([u], f.name, { type: f.type, lastModified: Date.now() });
  }
  var dt = new DataTransfer();
  for (var k = 0; k < payload.files.length; k++) dt.items.add(toFile(payload.files[k]));

  function viaInput(el) {
    el.files = dt.files;
    fire(el, new Event('change', opt()));
    return 'ok:input';
  }

  function viaPaste(el) {
    el.focus({ preventScroll: true });
    return !fire(el, new ClipboardEvent('paste', opt({ clipboardData: dt })));
  }

  function viaDrop(el) {
    fire(el, new DragEvent('dragenter', opt({ dataTransfer: dt })));
    fire(el, new DragEvent('dragover', opt({ dataTransfer: dt })));
    return !fire(el, new DragEvent('drop', opt({ dataTransfer: dt })));
  }

  var input = pickInput();
  var ed = pickEditable();

  try {
    if (mode === 'input') {
      if (!input) return 'fail:no-input';
      return viaInput(input);
    }
    // weak = 事件送到了，但网页没有 preventDefault。不排除它其实处理了（有的网页处理完不调用）
    if (mode === 'paste') {
      if (!ed) return 'fail:no-target';
      return viaPaste(ed) ? 'ok:paste' : 'weak:paste';
    }
    if (mode === 'drop') {
      if (!ed) return 'fail:no-target';
      return viaDrop(ed) ? 'ok:drop' : 'weak:drop';
    }
    if (mode === 'auto') {
      // 有文件选择框就用它（最正规）；没有就模拟一次"粘贴"；
      // 粘贴没人接（没 preventDefault）再模拟一次"拖放"。
      if (input) return viaInput(input);
      if (!ed) return 'fail:no-target';
      if (viaPaste(ed)) return 'ok:paste';
      if (viaDrop(ed)) return 'ok:drop';
      return 'fail:no-handler';
    }
  } catch (e) {
    return 'error:' + (e && e.message ? e.message : e);
  }
  return 'fail:mode';
})();
