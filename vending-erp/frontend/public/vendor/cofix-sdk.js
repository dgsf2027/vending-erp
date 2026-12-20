/**
 * cofix-sdk.js — bug.vvaix.com 跨系统通用提报 SDK（单文件零依赖 · 严格 CSP 合规 · 零内联事件）
 *
 * 支持：
 * - 30s/60s 接口与控制台错误无感遥测（自动剥离查询串防泄露凭据）
 * - DOM 点选瞄准 + 零跨域污染合成快照
 * - 屏幕捕获与框选裁剪（不支持时自动降级点选）
 * - 6 工具画布标注（矩形 / 椭圆 / 箭头 / 画笔 / 马赛克 / 文字 + 撤销 / 清空）
 * - 保护性隐名开关与姓名 / 手机号 / 邮箱自动擦除
 * - 四维清晰度实时评分（定位 / 现象 / 预期 / 物证，S 1.2x ~ C 0.5x）
 * - 可拖拽悬浮胶囊与语音转写钩子
 * - 零内联事件处理器（无 onclick/onchange/oninput）、支持 cspNonce
 */
(function initCofixSdkFactory(globalScope) {
  'use strict';

  var MAX_SHOTS = 3;
  var MAX_DIM = 1600;
  var TELEMETRY_WINDOW_MS = 60000;
  var ANNOTATION_TOOLS = ['rect', 'ellipse', 'arrow', 'brush', 'mosaic', 'text'];
  var ANNOTATION_COLORS = ['#ef4444', '#f59e0b', '#22c55e', '#3b82f6', '#6b7280', '#ffffff'];
  var ANNOTATION_SIZES = {sm: 0.65, md: 1.0, lg: 1.65};

  /** @param {string} rawUrl */
  function sanitizePathOnly(rawUrl) {
    try {
      var u = new URL(String(rawUrl || ''), globalScope.location ? globalScope.location.origin : 'https://vvaix.com');
      return u.pathname;
    } catch (_e) {
      return String(rawUrl || '').split('?')[0].slice(0, 180);
    }
  }

  /**
   * 保护性匿名擦除：抹除提报人姓名、中国大陆手机号与邮箱，避免明文进正文或截图。
   * @param {string} str
   * @param {boolean} isAnon
   * @param {string} [actorName]
   */
  function maskSensitiveText(str, isAnon, actorName) {
    var out = String(str || '');
    if (!isAnon) return out;
    var name = String(actorName || '').trim();
    if (name && name.length >= 2) {
      out = out.split(name).join('***');
    }
    out = out.replace(/(?<!\d)1[3-9]\d{9}(?!\d)/g, '1**********');
    out = out.replace(/(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)/g, '******************');
    out = out.replace(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g, '***@***');
    return out;
  }

  function scrubPiiAlways(str) {
    return String(str || '')
      .replace(/(?<!\d)1[3-9]\d{9}(?!\d)/g, '1**********')
      .replace(/(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)/g, '******************');
  }

  var MIN_SUBMIT_SCORE = 70;
  var RECOMMEND_SCORE = 80;
  var MAX_UNIFIED_TITLE_LEN = 48;
  var SDK_R3_RE = /schema|migration|prisma|mysql|sql|sso|auth|权限|密钥|账本|资金|交易|绩效账务|跨系统|删表|加列|改列|月结|锁账|银行勾对|凭证导出|分红结算|押金|租金流水|整数分|证件号加密|ID_CIPHER_KEY|orgId|跨租户|security-headers|CSP/i;
  var SDK_T4_RE = /盘点扫码|扫码上传|摄像头|相机扫码|精臣|标签机|蓝牙打印|USB打印/i;
  var SDK_BUG_RE = /500|502|503|401|403|404|报错|失败|无法|崩溃|白屏|点不动|用不了|打不开|失真|丢字|空闲|不显示|没更新|未更新|不更新|残留|错位|重叠|遮挡|乱码|卡死|转圈|异常|缺字段|不生效|变回旧值|保存不了|没反应|无反应|断链|超时/i;
  var SDK_WISH_RE = /新增.*功能|增加.*功能|加个.*功能|能不能加|支持.*导出|悬浮窗|构思|许愿|共用.*套餐|语音.*建任务|手机装个|手机安装app|新功能|想要个|同步登录功能/i;
  var SDK_SOFT_WISH_RE = /希望|想要|建议/i;
  var SDK_TWEAK_RE = /微调|间距|颜色|字体|错别字|排版|按钮太挤|样式|对齐|文案|顺手/i;
  var SDK_QUESTION_RE = /^(?:请问|怎么|如何|在哪里|在哪儿|为啥|为什么)|怎么用|在哪里.*建|找不到入口|[?？]$/i;
  var SDK_ACTION_RE = /点击|点|填写|打开|切换|提交|保存|报错|闪退|重叠|遮挡|白屏|无法|不能|失败|没反应|无反应|不更新|没更新|未更新|显示|丢失|卡住|卡死|错位|重复|刷新|导出|搜索|撤回|删除|超时|失真|丢字|转圈|空闲|残留|语音|悬浮窗|新建|找不到|入口|加列|不生效/;
  var SDK_GARBAGE_FILE_RE = /(?:企业微信截图|微信截图|微信图片|截屏|屏幕快照|Screenshot|Screen[\s_-]?Shot|IMG_|Snipaste|WeChat|paste|image)[_\s-]*[0-9a-zA-Z._-]*/gi;
  var SDK_FILLER_PREFIX_RE = /^(?:你好[，,、!\s]*|您好[，,、!\s]*|请问[一下下，,、\s]*|麻烦(?:帮忙)?(?:看一下|看看|处理一下)?[，,、：\s]*|想问一下[，,、\s]*|一个关于|关于|反馈一下[，,、：\s]*|报个?bug[，,、：\s]*|我希望|希望|我想要|想要|建议)/i;
  var SDK_FILLER_SUFFIX_RE = /(?:，|,)?\s*(?:希望尽快修一下|希望修一下|麻烦看一下|麻烦处理一下|帮忙看看|谢谢|辛苦了|请排查|请处理)[!！。.]*$/g;

  function suggestCategory(content, hasAtt) {
    var clean = String(content || '').trim();
    if (!clean && hasAtt) return 'bug';
    if (!clean) return '';
    if (SDK_BUG_RE.test(clean) || SDK_R3_RE.test(clean)) return 'bug';
    if (SDK_WISH_RE.test(clean) || (SDK_SOFT_WISH_RE.test(clean) && !SDK_TWEAK_RE.test(clean))) return 'feature';
    if (SDK_QUESTION_RE.test(clean)) return 'question';
    return 'ux';
  }

  function buildAutoTicketTitle(opts) {
    var o = opts || {};
    var kind = String(o.kind || '').toLowerCase();
    var tagMap = {bug: '【故障】', ux: '【体验】', ux_pain: '【体验】', tweak: '【体验】', feature: '【许愿】', wish: '【许愿】', question: '【咨询】', hallucination: '【口径】'};
    var clean = String(o.content || o.phenomenon || '').trim();
    var isPureShot = !clean && Number(o.attachmentsCount || 0) > 0;
    var tag = isPureShot ? '【待补述】' : (tagMap[kind] || '');
    var rawLoc = String(o.location || '').split(/[·/>|]/).map(function m(s) { return s.trim(); }).filter(Boolean).pop() || '';
    var shortLoc = (rawLoc === '/' ? '' : rawLoc).slice(0, 12);
    if (isPureShot) {
      return (shortLoc ? (tag + shortLoc + ' · 现场截图反馈') : (tag + '现场截图反馈')).slice(0, MAX_UNIFIED_TITLE_LEN);
    }
    if (!clean) return '';
    var cleaned = clean.replace(SDK_GARBAGE_FILE_RE, '').replace(/\s+/g, ' ').trim();
    var first = (cleaned.split(/[。！？!\n；;]/)[0] || cleaned).trim()
      .replace(SDK_FILLER_PREFIX_RE, '')
      .replace(SDK_FILLER_SUFFIX_RE, '')
      .replace(/^[：:，,、\s-]+/, '')
      .trim();
    if (first.length < 3) first = cleaned;
    var dupLoc = Boolean(shortLoc && first.slice(0, shortLoc.length + 4).indexOf(shortLoc) >= 0);
    var prefix = (!shortLoc || dupLoc) ? tag : (tag + shortLoc + ' · ');
    var maxBody = Math.max(10, MAX_UNIFIED_TITLE_LEN - prefix.length);
    var body = first.length > maxBody ? (first.slice(0, maxBody - 1).replace(/[，,、：:\s]+$/, '') + '…') : first;
    return prefix + body;
  }

  /**
   * 四维清晰度实时评分（25 定位 + 35 描述 + 15 意图完整 + 25 证据 = 100；S≥90 1.2x · A≥80 1.0x · B≥70 0.8x · C<70 0.5x）。
   * @param {{location?: string, phenomenon?: string, expected?: string, content?: string, category?: string, hasExplicitCategory?: boolean, attachmentsCount?: number, hasTelemetry?: boolean}} input
   */
  function evaluateDraftClarity(input) {
    var inp = input || {};
    var loc = String(inp.location || '').trim();
    var phen = String(inp.phenomenon || inp.content || '').trim();
    var exp = String(inp.expected || '').trim();
    var cat = String(inp.category || '').trim().toLowerCase();
    var hasExplicitCat = inp.hasExplicitCategory !== undefined ? Boolean(inp.hasExplicitCategory) : Boolean(cat);
    var hasShot = Number(inp.attachmentsCount || 0) > 0;
    var hasTel = Boolean(inp.hasTelemetry);
    var compact = phen.replace(/\s+/g, '');
    var len = compact.length;
    var uniqMap = {};
    var uniqCnt = 0;
    for (var i = 0; i < compact.length; i++) {
      var ch = compact[i];
      if (!uniqMap[ch]) { uniqMap[ch] = 1; uniqCnt += 1; }
    }
    var isTrivial = len === 0 || uniqCnt < 4 || /^(?:1+|a+|测试+|不好用|卡顿|有问题|bug|报错)$/i.test(compact);

    var dLocation = loc.length >= 2 ? 25 : (/页|菜单|弹窗|按钮|列表|\/[a-z0-9_-]+/i.test(phen) ? 16 : 0);
    var dPhenomenon = 0;
    if (len === 0) dPhenomenon = 0;
    else if (isTrivial) dPhenomenon = 6;
    else if (len >= 18 && (SDK_ACTION_RE.test(phen) || uniqCnt >= 12)) dPhenomenon = 35;
    else if (len >= 12 && (SDK_ACTION_RE.test(phen) || uniqCnt >= 9)) dPhenomenon = 25;
    else if (len >= 6) dPhenomenon = 15;
    else if (len >= 4) dPhenomenon = 9;

    var dExpected = 0;
    if (exp.length >= 6) dExpected = 15;
    else if (!isTrivial && dPhenomenon >= 25) dExpected = hasExplicitCat ? 15 : 10;
    else if (!isTrivial && dPhenomenon >= 15) dExpected = hasExplicitCat ? 10 : 5;
    else if (hasExplicitCat && len > 0) dExpected = 6;
    else if (len > 0) dExpected = 4;

    var isWishOrQuestion = cat === 'feature' || cat === 'wish' || cat === 'question';
    var dEvidence = 0;
    if (hasShot) dEvidence = 25;
    else if (hasTel) dEvidence = 18;
    else if (isWishOrQuestion && len >= 20 && dPhenomenon >= 35) dEvidence = cat === 'question' ? 5 : 10;
    else if (len >= 28 && dPhenomenon >= 35) dEvidence = 5;
    else if (len > 0) dEvidence = 5;

    var score = Math.min(100, dLocation + dPhenomenon + dExpected + dEvidence);
    var grade = score >= 90 ? 'S' : score >= 80 ? 'A' : score >= MIN_SUBMIT_SCORE ? 'B' : 'C';
    var weight = grade === 'S' ? 1.2 : grade === 'A' ? 1.0 : grade === 'B' ? 0.8 : 0.5;
    var blocked = score < MIN_SUBMIT_SCORE;
    var warn = score >= MIN_SUBMIT_SCORE && score < RECOMMEND_SCORE;

    var missing = [];
    if (dPhenomenon < 25) missing.push('写清操作和现象');
    if (!hasShot && !isWishOrQuestion) missing.push('附 1 张截图');
    var advise = blocked
      ? ('低于 ' + MIN_SUBMIT_SCORE + ' 分无法提交，建议重写：' + (missing.join('，或') || '补充具体场景'))
      : (warn ? ('已达提交线，建议完善：' + (missing.join(' / ') || '再补细节') + '（≥80 更佳）') : '');

    return {
      score: score,
      grade: grade,
      weight: weight,
      blocked: blocked,
      warn: warn,
      minSubmitScore: MIN_SUBMIT_SCORE,
      advise: advise,
      dims: {
        location: dLocation,
        phenomenon: dPhenomenon,
        expected: dExpected,
        evidence: dEvidence,
      },
      tip: advise || '信息完整，可直接提交',
    };
  }

  /**
   * 计算箭头多边形几何坐标（供 Canvas 渲染与单测共用）。
   */
  function computeArrowGeometry(x1, y1, x2, y2, headLen) {
    var dx = x2 - x1;
    var dy = y2 - y1;
    var angle = Math.atan2(dy, dx);
    var len = Math.max(8, Number(headLen) || 14);
    var spread = Math.PI / 6;
    return {
      tip: {x: x2, y: y2},
      left: {x: x2 - len * Math.cos(angle - spread), y: y2 - len * Math.sin(angle - spread)},
      right: {x: x2 - len * Math.cos(angle + spread), y: y2 - len * Math.sin(angle + spread)},
    };
  }

  /**
   * 将画笔路径离散化为马赛克网格坐标集合。
   */
  function computeMosaicCells(points, cellSize) {
    var size = Math.max(6, Number(cellSize) || 12);
    var seen = {};
    var cells = [];
    for (var i = 0; i < (points || []).length; i++) {
      var pt = points[i];
      var cx = Math.floor(pt.x / size) * size;
      var cy = Math.floor(pt.y / size) * size;
      var key = cx + ',' + cy;
      if (!seen[key]) {
        seen[key] = true;
        cells.push({x: cx, y: cy, size: size});
      }
    }
    return cells;
  }

  /**
   * 在 2D Canvas 上渲染 6 种标注矢量对象。
   */
  function renderAnnotationsOnContext(ctx, items, canvasWidth) {
    var scale = Math.max(0.7, (Number(canvasWidth) || 840) / 840);
    for (var i = 0; i < (items || []).length; i++) {
      var it = items[i];
      if (!it || ANNOTATION_TOOLS.indexOf(it.tool) < 0) continue;
      var sizeMul = ANNOTATION_SIZES[it.size] || 1.0;
      var lineW = Math.max(2, 3 * scale * sizeMul);
      ctx.save();
      ctx.strokeStyle = it.color || '#ef4444';
      ctx.fillStyle = it.color || '#ef4444';
      ctx.lineWidth = lineW;
      ctx.lineCap = 'round';
      ctx.lineJoin = 'round';

      if (it.tool === 'rect') {
        ctx.strokeRect(it.x, it.y, it.w, it.h);
      } else if (it.tool === 'ellipse') {
        ctx.beginPath();
        ctx.ellipse(it.x + it.w / 2, it.y + it.h / 2, Math.abs(it.w / 2), Math.abs(it.h / 2), 0, 0, Math.PI * 2);
        ctx.stroke();
      } else if (it.tool === 'arrow') {
        ctx.beginPath();
        ctx.moveTo(it.x1, it.y1);
        ctx.lineTo(it.x2, it.y2);
        ctx.stroke();
        var geo = computeArrowGeometry(it.x1, it.y1, it.x2, it.y2, 14 * scale * sizeMul);
        ctx.beginPath();
        ctx.moveTo(geo.tip.x, geo.tip.y);
        ctx.lineTo(geo.left.x, geo.left.y);
        ctx.lineTo(geo.right.x, geo.right.y);
        ctx.closePath();
        ctx.fill();
      } else if (it.tool === 'brush' && Array.isArray(it.points) && it.points.length > 1) {
        ctx.beginPath();
        ctx.moveTo(it.points[0].x, it.points[0].y);
        for (var p = 1; p < it.points.length; p++) {
          ctx.lineTo(it.points[p].x, it.points[p].y);
        }
        ctx.stroke();
      } else if (it.tool === 'mosaic') {
        var cells = computeMosaicCells(it.points || [], Math.round(12 * scale * sizeMul));
        ctx.fillStyle = '#27272a';
        for (var c = 0; c < cells.length; c++) {
          ctx.fillRect(cells[c].x, cells[c].y, cells[c].size, cells[c].size);
        }
      } else if (it.tool === 'text' && it.text) {
        var fontPx = Math.round(18 * scale * sizeMul);
        ctx.font = '600 ' + fontPx + 'px system-ui, -apple-system, sans-serif';
        ctx.lineWidth = Math.max(3, fontPx * 0.16);
        ctx.strokeStyle = '#0f0d0b';
        ctx.strokeText(it.text, it.x, it.y);
        ctx.fillText(it.text, it.x, it.y);
      }
      ctx.restore();
    }
  }

  /**
   * 构造 DOM 元素稳定选择器描述（优先 data-testid > #id > tag.class）。
   */
  function describeDomElement(el) {
    if (!el || (el.nodeType !== undefined && el.nodeType !== 1) || !el.tagName) {
      return {selector: '', elementLabel: '', testId: '', textSnippet: '', sourceLoc: '', repairFeature: '', componentId: '', isPrivate: false};
    }
    var testId = el.getAttribute('data-testid') || '';
    var selector = '';
    if (testId) {
      selector = '[data-testid="' + testId + '"]';
    } else if (el.id) {
      selector = '#' + el.id;
    } else {
      var cls = String(el.className || '').trim().split(/\s+/).filter(Boolean).slice(0, 2).join('.');
      selector = el.tagName.toLowerCase() + (cls ? '.' + cls : '');
    }
    var isPrivate = Boolean(
      (typeof el.hasAttribute === 'function' && el.hasAttribute('data-private'))
      || (typeof el.closest === 'function' && el.closest('[data-private]'))
    );
    var sourceLoc = (typeof el.getAttribute === 'function' && el.getAttribute('data-loc')) || '';
    var repairFeature = (typeof el.getAttribute === 'function' && el.getAttribute('data-repair-feature')) || '';
    var componentId = (typeof el.getAttribute === 'function' && el.getAttribute('data-component-id')) || '';
    if (!sourceLoc && typeof el.closest === 'function') {
      var locHost = el.closest('[data-loc]');
      if (locHost && typeof locHost.getAttribute === 'function') sourceLoc = locHost.getAttribute('data-loc') || '';
    }
    var rawSnippet = isPrivate
      ? '[已遮盖隐私元素]'
      : String(el.innerText || (typeof el.getAttribute === 'function' && (el.getAttribute('aria-label') || el.getAttribute('placeholder'))) || '');
    var snippet = rawSnippet.replace(/\s+/g, ' ').trim().slice(0, 80);
    return {
      selector: selector,
      elementLabel: snippet || selector,
      testId: testId,
      textSnippet: snippet,
      sourceLoc: sourceLoc,
      repairFeature: repairFeature,
      componentId: componentId,
      isPrivate: isPrivate,
    };
  }

  /**
   * 30 秒 / 30 步脱敏操作复现录制器（移植自博观 useReproductionRecorder.ts + capture-utils.ts）。
   */
  var MAX_REPRO_STEPS = 30;
  var MAX_REPRO_MS = 30000;

  function maskActionLabel(raw) {
    return String(raw || '')
      .replace(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g, '[已遮盖]')
      .replace(/\d+(?:[.,]\d+)*/g, '[数值]')
      .replace(/\s+/g, ' ')
      .trim()
      .slice(0, 60);
  }

  function createReproductionRecorder(opts) {
    var o = opts || {};
    var maxSteps = o.maxSteps || MAX_REPRO_STEPS;
    var maxMs = o.maxMs || MAX_REPRO_MS;
    var nowFn = o.now || Date.now;
    var active = false;
    var startedAt = 0;
    var steps = [];

    function pushStep(step) {
      if (!active) return false;
      var ts = nowFn();
      if (ts - startedAt > maxMs || steps.length >= maxSteps) {
        active = false;
        return false;
      }
      steps.push(step);
      return true;
    }

    return {
      start: function start() {
        active = true;
        startedAt = nowFn();
        steps = [];
      },
      stop: function stop() {
        active = false;
        return steps.slice();
      },
      isActive: function isActive() { return active; },
      recordClick: function recordClick(el, route) {
        if (!el || !el.tagName) return false;
        var tag = String(el.tagName).toUpperCase();
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable) return false;
        var info = describeDomElement(el);
        if (info.isPrivate) return false;
        return pushStep({
          type: 'click',
          atOffsetMs: Math.max(0, nowFn() - startedAt),
          route: sanitizePathOnly(route || '/'),
          selector: info.selector,
          label: maskActionLabel(info.textSnippet || info.elementLabel),
          sourceLoc: info.sourceLoc || '',
        });
      },
      recordNavigate: function recordNavigate(toRoute, kind) {
        return pushStep({
          type: kind === 'tab_change' ? 'tab_change' : 'navigate',
          atOffsetMs: Math.max(0, nowFn() - startedAt),
          route: sanitizePathOnly(toRoute || '/'),
          label: kind === 'tab_change' ? '切换页签' : '页面跳转',
        });
      },
      getSteps: function getSteps() { return steps.slice(); },
    };
  }

  /**
   * 浏览器端 16kHz / 16-bit 单声道 PCM WAV 编码与校验（移植自博观 normalizeRepairAudio.ts + repair-audio.ts）。
   */
  var TARGET_WAV_SAMPLE_RATE = 16000;
  var MAX_VOICE_SECONDS = 30;

  function encodePcm16MonoWav(floatSamples, sourceSampleRate) {
    var srcRate = Number(sourceSampleRate) || TARGET_WAV_SAMPLE_RATE;
    var srcLen = floatSamples ? floatSamples.length : 0;
    var ratio = srcRate / TARGET_WAV_SAMPLE_RATE;
    var outLen = Math.min(TARGET_WAV_SAMPLE_RATE * MAX_VOICE_SECONDS, Math.max(0, Math.floor(srcLen / ratio)));
    var dataBytes = outLen * 2;
    var buf = new ArrayBuffer(44 + dataBytes);
    var view = new DataView(buf);
    function writeStr(offset, str) {
      for (var i = 0; i < str.length; i += 1) view.setUint8(offset + i, str.charCodeAt(i));
    }
    writeStr(0, 'RIFF');
    view.setUint32(4, 36 + dataBytes, true);
    writeStr(8, 'WAVE');
    writeStr(12, 'fmt ');
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true); // PCM
    view.setUint16(22, 1, true); // mono
    view.setUint32(24, TARGET_WAV_SAMPLE_RATE, true);
    view.setUint32(28, TARGET_WAV_SAMPLE_RATE * 2, true);
    view.setUint16(32, 2, true);
    view.setUint16(34, 16, true);
    writeStr(36, 'data');
    view.setUint32(40, dataBytes, true);
    for (var j = 0; j < outLen; j += 1) {
      var idx = Math.min(srcLen - 1, Math.floor(j * ratio));
      var clamped = Math.max(-1, Math.min(1, Number(floatSamples[idx]) || 0));
      view.setInt16(44 + j * 2, clamped < 0 ? Math.round(clamped * 0x8000) : Math.round(clamped * 0x7fff), true);
    }
    return new Uint8Array(buf);
  }

  function validatePcm16MonoWavHeader(bytes) {
    if (!bytes || bytes.length < 44) return {ok: false, reason: 'WAV_TOO_SHORT'};
    var view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    var riff = String.fromCharCode(bytes[0], bytes[1], bytes[2], bytes[3]);
    var wave = String.fromCharCode(bytes[8], bytes[9], bytes[10], bytes[11]);
    var audioFormat = view.getUint16(20, true);
    var channels = view.getUint16(22, true);
    var sampleRate = view.getUint32(24, true);
    var bitsPerSample = view.getUint16(34, true);
    var dataBytes = view.getUint32(40, true);
    var durationSec = dataBytes / (sampleRate * channels * (bitsPerSample / 8) || 1);
    if (riff !== 'RIFF' || wave !== 'WAVE') return {ok: false, reason: 'WAV_MAGIC_INVALID'};
    if (audioFormat !== 1 || channels !== 1 || sampleRate !== TARGET_WAV_SAMPLE_RATE || bitsPerSample !== 16) {
      return {ok: false, reason: 'WAV_CONTRACT_MISMATCH'};
    }
    if (durationSec > MAX_VOICE_SECONDS + 0.2) return {ok: false, reason: 'WAV_DURATION_EXCEEDED'};
    return {ok: true, sampleRate: sampleRate, channels: channels, bitsPerSample: bitsPerSample, durationSec: Number(durationSec.toFixed(2))};
  }

  /**
   * 20,000 节点布局几何与隐私遮盖安全哨兵（移植自博观 snapshot-layout.ts）。
   */
  var MAX_SNAPSHOT_NODES = 20000;

  function inspectLayoutSafety(doc) {
    if (!doc || typeof doc.querySelectorAll !== 'function') {
      return {safe: true, nodeCount: 0, privateNodeCount: 0, reason: ''};
    }
    var allNodes = doc.querySelectorAll('*');
    var nodeCount = allNodes.length;
    var privateNodes = doc.querySelectorAll('[data-private], input[type="password"]');
    if (nodeCount > MAX_SNAPSHOT_NODES) {
      return {safe: false, nodeCount: nodeCount, privateNodeCount: privateNodes.length, reason: 'DOM_NODE_LIMIT_EXCEEDED'};
    }
    return {safe: true, nodeCount: nodeCount, privateNodeCount: privateNodes.length, reason: ''};
  }

  /**
   * 构造完整提报载荷（供单测与真实提交共用）。
   */
  function buildSubmitPayload(opts) {
    var o = opts || {};
    var isAnon = Boolean(o.isAnon);
    var actorName = String(o.actorName || '');
    var location = maskSensitiveText(o.location || sanitizePathOnly(o.route || ''), isAnon, actorName);
    var phenomenon = maskSensitiveText(o.phenomenon || o.content || '', isAnon, actorName);
    var expected = maskSensitiveText(o.expected || '', isAnon, actorName);
    var content = maskSensitiveText(o.content || phenomenon, isAnon, actorName);
    var kind = String(o.kind || '');
    var clarity = evaluateDraftClarity({
      location: location,
      phenomenon: phenomenon,
      expected: expected,
      content: content,
      category: kind,
      hasExplicitCategory: Boolean(kind),
      attachmentsCount: (o.attachments || []).length,
      hasTelemetry: Boolean(o.telemetry && (o.telemetry.recentApiError || o.telemetry.consoleError)),
    });
    var autoTitle = buildAutoTicketTitle({
      kind: kind || suggestCategory(content, (o.attachments || []).length),
      content: content,
      location: location,
      attachmentsCount: (o.attachments || []).length,
    });
    return {
      projectKey: String(o.projectKey || 'zhishi'),
      kind: kind || 'bug',
      source: 'sdk',
      isAnon: isAnon,
      enforceSubmitGate: Boolean(o.enforceSubmitGate),
      title: maskSensitiveText(o.title || autoTitle || phenomenon.slice(0, 48), isAnon, actorName),
      content: content,
      route: isAnon ? sanitizePathOnly(o.route || '/') : String(o.route || '/'),
      clarityScore: clarity.score,
      structured: {
        location: location,
        phenomenon: phenomenon,
        expected: expected,
      },
      techContext: {
        selector: o.selector || '',
        elementLabel: maskSensitiveText(o.elementLabel || '', isAnon, actorName),
        sourceLoc: String(o.sourceLoc || ''),
        route: sanitizePathOnly(o.route || '/'),
        viewport: o.viewport || '',
        recentApiError: o.telemetry ? (o.telemetry.recentApiError || '') : '',
        consoleError: o.telemetry ? (o.telemetry.consoleError || '') : '',
      },
      sourceLoc: String(o.sourceLoc || ''),
      voiceTranscript: maskSensitiveText(o.voiceTranscript || '', isAnon, actorName),
      reproSteps: Array.isArray(o.reproSteps) ? o.reproSteps.slice(0, MAX_REPRO_STEPS) : [],
      attachments: (o.attachments || []).slice(0, MAX_SHOTS).map(function mapAtt(a) {
        return {label: a.label || 'screenshot', dataUrl: a.dataUrl, width: a.width || 0, height: a.height || 0};
      }),
    };
  }

  // ==================== 浏览器运行态（仅在存在 document/window 时挂载 UI） ====================

  var telemetryBuffer = {apiErrors: [], consoleErrors: []};
  var telemetryHooked = false;

  function installTelemetryHooks() {
    if (telemetryHooked || typeof globalScope.window === 'undefined') return;
    telemetryHooked = true;
    var win = globalScope.window;
    if (typeof win.fetch === 'function' && !win.__cofixFetchHooked) {
      win.__cofixFetchHooked = true;
      var origFetch = win.fetch.bind(win);
      win.fetch = function wrappedFetch(input, init) {
        var urlStr = typeof input === 'string' ? input : (input && input.url ? input.url : '');
        var cleanPath = sanitizePathOnly(urlStr);
        var isSelf = cleanPath.indexOf('/api/tickets') >= 0 || cleanPath.indexOf('/api/cofix/') >= 0;
        return origFetch(input, init).then(
          function onResp(resp) {
            if (!isSelf && resp && resp.status >= 400) {
              telemetryBuffer.apiErrors.push({text: resp.status + ' ' + cleanPath, at: Date.now()});
              if (telemetryBuffer.apiErrors.length > 20) telemetryBuffer.apiErrors.shift();
            }
            return resp;
          },
          function onErr(err) {
            if (!isSelf) {
              telemetryBuffer.apiErrors.push({
                text: 'NET_ERR ' + cleanPath + ': ' + String(err && err.message || err).slice(0, 80),
                at: Date.now(),
              });
              if (telemetryBuffer.apiErrors.length > 20) telemetryBuffer.apiErrors.shift();
            }
            throw err;
          },
        );
      };
    }

    win.addEventListener('error', function onWinError(ev) {
      var msg = String((ev && (ev.message || (ev.error && ev.error.message))) || 'WindowError').slice(0, 180);
      telemetryBuffer.consoleErrors.push({text: msg, at: Date.now()});
      if (telemetryBuffer.consoleErrors.length > 20) telemetryBuffer.consoleErrors.shift();
    });

    win.addEventListener('unhandledrejection', function onRej(ev) {
      var r = ev && ev.reason;
      var msg = String((r && r.message) || r || 'UnhandledRejection').slice(0, 180);
      telemetryBuffer.consoleErrors.push({text: msg, at: Date.now()});
      if (telemetryBuffer.consoleErrors.length > 20) telemetryBuffer.consoleErrors.shift();
    });
  }

  function getRecentTelemetry() {
    var cutoff = Date.now() - TELEMETRY_WINDOW_MS;
    var recentApis = telemetryBuffer.apiErrors.filter(function f(e) { return e.at >= cutoff; });
    var recentConsole = telemetryBuffer.consoleErrors.filter(function f(e) { return e.at >= cutoff; });
    var win = globalScope.window;
    return {
      recentApiError: recentApis.length ? recentApis[recentApis.length - 1].text : '',
      consoleError: recentConsole.length ? recentConsole[recentConsole.length - 1].text : '',
      viewport: win ? (win.innerWidth + 'x' + win.innerHeight) : '',
      route: win && win.location ? sanitizePathOnly(win.location.pathname) : '/',
    };
  }

  var SDK_STYLES = [
    '.cfx-fab{position:fixed;right:14px;bottom:84px;z-index:2147483000;display:flex;align-items:center;gap:6px;padding:9px 14px;border-radius:999px;border:1px solid #36322e;background:#181613;color:#f0eeeb;font:600 13px/1.2 system-ui,-apple-system,sans-serif;box-shadow:0 8px 24px rgba(0,0,0,.45);cursor:pointer;user-select:none;touch-action:none}',
    '.cfx-fab:hover{border-color:#43cae7;color:#43cae7}',
    '.cfx-fab-dot{width:8px;height:8px;border-radius:50%;background:#43cae7}',
    '.cfx-backdrop{position:fixed;inset:0;z-index:2147483001;background:rgba(5,4,3,.72);display:flex;align-items:center;justify-content:center;padding:16px}',
    '.cfx-backdrop.cfx-hidden{display:none}',
    '.cfx-modal{width:100%;max-width:520px;background:#181613;color:#f0eeeb;border:1px solid #36322e;border-radius:14px;padding:18px;box-shadow:0 16px 40px rgba(0,0,0,.55);font:14px/1.5 system-ui,-apple-system,sans-serif}',
    '.cfx-head{display:flex;align-items:center;justify-content:space-between;margin-bottom:12px}',
    '.cfx-title{font-size:15px;font-weight:600;margin:0}',
    '.cfx-close{background:transparent;border:1px solid #36322e;color:#afaaa4;border-radius:8px;width:28px;height:28px;cursor:pointer}',
    '.cfx-row{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:10px}',
    '.cfx-pill{padding:5px 10px;border-radius:999px;border:1px solid #36322e;background:#211f1c;color:#afaaa4;font-size:12px;cursor:pointer}',
    '.cfx-pill.cfx-active{border-color:#43cae7;background:rgba(67,202,231,.14);color:#43cae7}',
    '.cfx-input,.cfx-textarea{width:100%;box-sizing:border-box;background:#0f0d0b;border:1px solid #36322e;border-radius:8px;color:#f0eeeb;padding:8px 10px;font:inherit;margin-bottom:8px}',
    '.cfx-textarea{min-height:84px;resize:vertical}',
    '.cfx-clarity{display:flex;align-items:center;justify-content:space-between;padding:8px 10px;border-radius:8px;background:#211f1c;font-size:12px;color:#afaaa4;margin-bottom:10px}',
    '.cfx-grade{font-weight:700;padding:2px 8px;border-radius:999px;background:rgba(67,202,231,.14);color:#43cae7}',
    '.cfx-actions{display:flex;align-items:center;justify-content:space-between;gap:8px;margin-top:10px}',
    '.cfx-btn{padding:7px 14px;border-radius:8px;border:1px solid #36322e;background:#211f1c;color:#f0eeeb;font-size:13px;cursor:pointer}',
    '.cfx-btn-pri{background:#43cae7;border-color:#43cae7;color:#06232b;font-weight:600}',
    '.cfx-shots{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:8px}',
    '.cfx-shot-thumb{width:84px;height:52px;object-fit:cover;border-radius:6px;border:1px solid #36322e}',
    '.cfx-status{font-size:12px;color:#52cd86;min-height:18px;margin-top:6px}',
    '.cfx-status.cfx-err{color:#f75d59}',
    '.cfx-aim-box{position:fixed;pointer-events:none;z-index:2147483002;border:2px solid #43cae7;background:rgba(67,202,231,.12);border-radius:4px}',
    '.cfx-aim-box.cfx-hidden{display:none}',
    '.cfx-label{display:flex;align-items:center;gap:6px;font-size:12px;color:#afaaa4;cursor:pointer}',
    '.cfx-pill.cfx-ai-hint{border-style:dashed;border-color:#43cae7;color:#43cae7}',
    '.cfx-autotitle{padding:7px 10px;border-radius:8px;background:#0f0d0b;border:1px solid #36322e;font-size:12.5px;color:#f0eeeb;margin-bottom:8px}',
    '.cfx-autotitle.cfx-hidden,.cfx-alert.cfx-hidden{display:none}',
    '.cfx-alert{padding:7px 10px;border-radius:8px;font-size:12px;margin-bottom:8px}',
    '.cfx-alert.cfx-block{background:rgba(247,93,89,.14);border:1px solid #f75d59;color:#f75d59;font-weight:600}',
    '.cfx-alert.cfx-warn{background:rgba(240,177,53,.14);border:1px solid #f0b135;color:#f0b135}',
    '.cfx-grade.cfx-err{background:rgba(247,93,89,.16);color:#f75d59}',
    '.cfx-grade.cfx-ok{background:rgba(82,205,134,.16);color:#52cd86}',
    '.cfx-btn-pri:disabled{opacity:.45;cursor:not-allowed}',
  ].join('\n');

  /**
   * 挂载无内联事件、CSP 安全的跨系统提报浮窗（极简版：无标题/位置/期望/隐名框，分类必选不默认，AI <70 禁交）。
   * @param {{
   *   apiBase: string,
   *   projectKey: string,
   *   getActorName?: () => string,
   *   cspNonce?: string,
   *   authToken?: string,
   *   enableTelemetry?: boolean,
   *   onSubmitted?: (ticket: unknown) => void,
   * }} options
   */
  function mount(options) {
    var doc = globalScope.document;
    var win = globalScope.window;
    if (!doc || !win) throw new Error('CofixSDK.mount requires a browser DOM environment');

    var cfg = options || {};
    var apiBase = String(cfg.apiBase || '').replace(/\/+$/, '');
    var projectKey = String(cfg.projectKey || 'zhishi');
    if (cfg.enableTelemetry !== false) installTelemetryHooks();

    var styleId = 'cofix-sdk-style';
    if (!doc.getElementById(styleId)) {
      var styleEl = doc.createElement('style');
      styleEl.id = styleId;
      if (cfg.cspNonce) styleEl.setAttribute('nonce', cfg.cspNonce);
      styleEl.textContent = SDK_STYLES;
      (doc.head || doc.documentElement).appendChild(styleEl);
    }

    var state = {
      kind: '',
      selector: '',
      elementLabel: '',
      sourceLoc: '',
      autoLocation: '',
      attachments: [],
      picking: false,
    };
    var recorder = createReproductionRecorder();
    function onDocRecordClick(ev) {
      if (!recorder.isActive()) return;
      var target = ev && ev.target;
      if (target && (fab.contains(target) || backdrop.contains(target))) return;
      recorder.recordClick(target, win.location ? win.location.pathname : '/');
    }

    // 1. 悬浮胶囊
    var fab = doc.createElement('button');
    fab.type = 'button';
    fab.className = 'cfx-fab';
    fab.setAttribute('data-testid', 'cofix-sdk-fab');
    var fabDot = doc.createElement('span');
    fabDot.className = 'cfx-fab-dot';
    var fabTxt = doc.createElement('span');
    fabTxt.textContent = '报问题';
    fab.appendChild(fabDot);
    fab.appendChild(fabTxt);

    // 2. 弹窗骨架（零内联事件）
    var backdrop = doc.createElement('div');
    backdrop.className = 'cfx-backdrop cfx-hidden';
    backdrop.setAttribute('data-testid', 'cofix-sdk-modal');

    var modal = doc.createElement('div');
    modal.className = 'cfx-modal';
    backdrop.appendChild(modal);

    var head = doc.createElement('div');
    head.className = 'cfx-head';
    var h3 = doc.createElement('h3');
    h3.className = 'cfx-title';
    h3.textContent = '问题反馈';
    var locTag = doc.createElement('span');
    locTag.className = 'cfx-pill';
    locTag.setAttribute('data-testid', 'cofix-sdk-loc-badge');
    var closeBtn = doc.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'cfx-close';
    closeBtn.textContent = '×';
    head.appendChild(h3);
    head.appendChild(locTag);
    head.appendChild(closeBtn);
    modal.appendChild(head);

    var shotsBox = doc.createElement('div');
    shotsBox.className = 'cfx-shots';
    modal.appendChild(shotsBox);

    var descInput = doc.createElement('textarea');
    descInput.className = 'cfx-textarea';
    descInput.placeholder = '说一下遇到的问题或许个愿…（标题将自动生成）';
    descInput.setAttribute('data-testid', 'cofix-sdk-content');
    modal.appendChild(descInput);

    // 输入工具行：截屏(点选快照) / 贴图 / 语音
    var capRow = doc.createElement('div');
    capRow.className = 'cfx-row';
    var pickBtn = doc.createElement('button');
    pickBtn.type = 'button';
    pickBtn.className = 'cfx-btn';
    pickBtn.textContent = '✂️ 截屏';
    pickBtn.setAttribute('data-testid', 'cofix-sdk-pick');
    capRow.appendChild(pickBtn);

    var fileLabel = doc.createElement('label');
    fileLabel.className = 'cfx-btn';
    fileLabel.textContent = '📎 贴图';
    var fileInput = doc.createElement('input');
    fileInput.type = 'file';
    fileInput.accept = 'image/png,image/jpeg,image/webp,image/gif';
    fileInput.style.display = 'none';
    fileInput.setAttribute('data-testid', 'cofix-sdk-file');
    fileLabel.appendChild(fileInput);
    capRow.appendChild(fileLabel);

    var voiceBtn = doc.createElement('button');
    voiceBtn.type = 'button';
    voiceBtn.className = 'cfx-btn';
    voiceBtn.textContent = '🎤 语音';
    voiceBtn.setAttribute('data-testid', 'cofix-sdk-voice');
    capRow.appendChild(voiceBtn);
    modal.appendChild(capRow);

    // 分类必选（不默认选中，AI 仅虚线建议）
    var verdictEl = doc.createElement('div');
    verdictEl.className = 'cfx-row';
    verdictEl.style.fontSize = '12.5px';
    verdictEl.style.fontWeight = '600';
    verdictEl.setAttribute('data-testid', 'cofix-sdk-verdict');
    modal.appendChild(verdictEl);

    var kindRow = doc.createElement('div');
    kindRow.className = 'cfx-row';
    var kinds = [
      {id: 'bug', label: '🐛 Bug'},
      {id: 'ux', label: '✨ 微调'},
      {id: 'feature', label: '🌠 许愿'},
      {id: 'question', label: '❓ 咨询'},
    ];
    var kindBtns = [];
    kinds.forEach(function mkKind(k) {
      var b = doc.createElement('button');
      b.type = 'button';
      b.className = 'cfx-pill';
      b.textContent = k.label;
      b.setAttribute('data-kind', k.id);
      b.setAttribute('data-testid', 'cofix-sdk-cat-' + k.id);
      b.addEventListener('click', function onKind() {
        state.kind = k.id;
        refreshUi();
      });
      kindBtns.push(b);
      kindRow.appendChild(b);
    });
    modal.appendChild(kindRow);

    // 自动标题预览
    var autoTitleEl = doc.createElement('div');
    autoTitleEl.className = 'cfx-autotitle cfx-hidden';
    autoTitleEl.setAttribute('data-testid', 'cofix-sdk-auto-title');
    modal.appendChild(autoTitleEl);

    // 分数门禁提示（<70 红拦 / 70-79 橙劝）
    var alertEl = doc.createElement('div');
    alertEl.className = 'cfx-alert cfx-hidden';
    alertEl.setAttribute('data-testid', 'cofix-sdk-score-alert');
    modal.appendChild(alertEl);

    // 底部：左实时 AI 评分，右提交
    var footer = doc.createElement('div');
    footer.className = 'cfx-actions';
    var clarityGrade = doc.createElement('span');
    clarityGrade.className = 'cfx-grade';
    clarityGrade.setAttribute('data-testid', 'cofix-sdk-clarity-grade');

    var submitBtn = doc.createElement('button');
    submitBtn.type = 'button';
    submitBtn.className = 'cfx-btn cfx-btn-pri';
    submitBtn.textContent = '请先选择分类';
    submitBtn.setAttribute('data-testid', 'cofix-sdk-submit');

    footer.appendChild(clarityGrade);
    footer.appendChild(submitBtn);
    modal.appendChild(footer);

    var statusEl = doc.createElement('div');
    statusEl.className = 'cfx-status';
    statusEl.setAttribute('data-testid', 'cofix-sdk-status');
    modal.appendChild(statusEl);

    var aimBox = doc.createElement('div');
    aimBox.className = 'cfx-aim-box cfx-hidden';

    if (cfg.hideVoiceButton) { voiceBtn.style.display = 'none'; }
    if (!cfg.hideFab) { doc.body.appendChild(fab); }
    doc.body.appendChild(backdrop);
    doc.body.appendChild(aimBox);

    function currentAutoLocation() {
      if (state.autoLocation) return state.autoLocation;
      if (typeof cfg.getLocationLabel === 'function') {
        var customLoc = String(cfg.getLocationLabel() || '').trim();
        if (customLoc) return customLoc;
      }
      var pageTitle = String((doc.title || '')).trim();
      var pathPart = sanitizePathOnly(win.location ? win.location.pathname : '/');
      return pageTitle || (pathPart !== '/' ? pathPart : projectKey);
    }

    function refreshUi() {
      var text = descInput.value.trim();
      var loc = currentAutoLocation();
      locTag.textContent = '📍 ' + loc.slice(0, 16);
      var tel = getRecentTelemetry();
      var suggested = suggestCategory(text, state.attachments.length > 0);
      var hardR3 = SDK_R3_RE.test(text);
      var hardT4 = SDK_T4_RE.test(text);
      var res = evaluateDraftClarity({
        location: loc,
        phenomenon: text,
        content: text,
        category: state.kind || suggested,
        hasExplicitCategory: Boolean(state.kind),
        attachmentsCount: state.attachments.length,
        hasTelemetry: Boolean(tel.recentApiError || tel.consoleError),
      });

      kindBtns.forEach(function upd(x) {
        var k = x.getAttribute('data-kind');
        var baseLbl = kinds.filter(function f(it) { return it.id === k; })[0].label;
        var isSel = state.kind === k;
        var isHint = !state.kind && Boolean(text || state.attachments.length) && suggested === k;
        x.classList.toggle('cfx-active', isSel);
        x.classList.toggle('cfx-ai-hint', isHint);
        x.textContent = isHint ? (baseLbl + ' · AI建议') : baseLbl;
      });

      if (!text && !state.attachments.length) {
        verdictEl.textContent = '* 请选择分类（必选）';
        autoTitleEl.className = 'cfx-autotitle cfx-hidden';
        alertEl.className = 'cfx-alert cfx-hidden';
        clarityGrade.className = 'cfx-grade';
        clarityGrade.textContent = 'AI 评分 ' + res.score + '分 · 需≥' + MIN_SUBMIT_SCORE;
        submitBtn.disabled = true;
        submitBtn.textContent = '提交';
        return res;
      }

      if (!state.kind) {
        verdictEl.textContent = '* 请先选择分类（必选）';
      } else if (hardR3) {
        verdictEl.textContent = '👤 人工研发接手（🔒 涉资金/权限/改表锁人工）';
      } else if (hardT4) {
        verdictEl.textContent = '👤 真机人工终验（📱 涉扫码/蓝牙打印硬件红线）';
      } else if (state.kind === 'feature') {
        verdictEl.textContent = '👤 进许愿池（人工）';
      } else if (state.kind === 'question') {
        verdictEl.textContent = '👤 人工答疑';
      } else {
        verdictEl.textContent = '🤖 知修自动修';
      }

      var autoTitle = buildAutoTicketTitle({
        kind: state.kind,
        content: text,
        location: loc,
        attachmentsCount: state.attachments.length,
      });
      autoTitleEl.className = 'cfx-autotitle';
      autoTitleEl.textContent = '自动标题：' + autoTitle;

      clarityGrade.className = 'cfx-grade' + (res.blocked ? ' cfx-err' : (res.grade === 'S' ? ' cfx-ok' : ''));
      clarityGrade.textContent = res.blocked
        ? ('AI 评分 ' + res.score + '分 · 需≥' + MIN_SUBMIT_SCORE)
        : ('AI 评分 ' + res.score + '分 · ' + res.grade + '档 (' + res.weight + 'x)');

      if (res.blocked) {
        alertEl.className = 'cfx-alert cfx-block';
        alertEl.textContent = '🚫 ' + res.advise;
      } else if (res.warn) {
        alertEl.className = 'cfx-alert cfx-warn';
        alertEl.textContent = '💡 ' + res.advise;
      } else {
        alertEl.className = 'cfx-alert cfx-hidden';
      }

      if (res.blocked) {
        submitBtn.disabled = true;
        submitBtn.textContent = '需 ≥' + MIN_SUBMIT_SCORE + ' 分才可提交';
      } else if (!state.kind) {
        submitBtn.disabled = false;
        submitBtn.textContent = '请先选择分类';
      } else {
        submitBtn.disabled = false;
        submitBtn.textContent = hardR3 || hardT4 || state.kind === 'question'
          ? '提交 · 👤 人工'
          : (state.kind === 'feature' ? '提交 · 🌠 许愿' : '提交 · 🤖 自动修');
      }
      return res;
    }

    function renderShots() {
      while (shotsBox.firstChild) shotsBox.removeChild(shotsBox.firstChild);
      state.attachments.forEach(function addImg(att) {
        var img = doc.createElement('img');
        img.className = 'cfx-shot-thumb';
        img.src = att.dataUrl;
        img.alt = att.label || 'snapshot';
        shotsBox.appendChild(img);
      });
      refreshUi();
    }

    function buildSyntheticSnapshot(info) {
      var canvas = doc.createElement('canvas');
      canvas.width = 840;
      canvas.height = 480;
      var ctx = canvas.getContext('2d');
      if (!ctx) return '';
      ctx.fillStyle = '#0f0d0b';
      ctx.fillRect(0, 0, 840, 480);
      ctx.strokeStyle = '#43cae7';
      ctx.lineWidth = 3;
      ctx.strokeRect(24, 24, 792, 432);
      ctx.fillStyle = '#f0eeeb';
      ctx.font = '600 20px system-ui, sans-serif';
      var rawLabel = String(info.elementLabel || '目标元素');
      var safeLabel = cfg.scrubPii !== false ? scrubPiiAlways(rawLabel) : rawLabel;
      ctx.fillText('目标元素：' + safeLabel.slice(0, 44), 48, 86);
      ctx.fillStyle = '#afaaa4';
      ctx.font = '15px monospace';
      var rawSel = String(info.selector || '');
      var safeSel = cfg.scrubPii !== false ? scrubPiiAlways(rawSel) : rawSel;
      ctx.fillText('Selector: ' + safeSel.slice(0, 64), 48, 130);
      ctx.fillText('Route: ' + sanitizePathOnly(win.location.pathname), 48, 166);
      renderAnnotationsOnContext(ctx, [{tool: 'rect', x: 40, y: 54, w: 760, h: 132, color: '#43cae7', size: 'md'}], 840);
      return canvas.toDataURL('image/png');
    }

    function openModal() {
      backdrop.classList.remove('cfx-hidden');
      refreshUi();
    }

    function closeModal() {
      backdrop.classList.add('cfx-hidden');
    }

    function onPickMove(ev) {
      if (!state.picking) return;
      var target = doc.elementFromPoint(ev.clientX, ev.clientY);
      if (!target || target === aimBox) return;
      var rect = target.getBoundingClientRect();
      aimBox.classList.remove('cfx-hidden');
      aimBox.style.left = rect.left + 'px';
      aimBox.style.top = rect.top + 'px';
      aimBox.style.width = rect.width + 'px';
      aimBox.style.height = rect.height + 'px';
    }

    function onPickClick(ev) {
      if (!state.picking) return;
      ev.preventDefault();
      ev.stopPropagation();
      state.picking = false;
      aimBox.classList.add('cfx-hidden');
      win.removeEventListener('pointermove', onPickMove, true);
      win.removeEventListener('click', onPickClick, true);
      var target = doc.elementFromPoint(ev.clientX, ev.clientY);
      var layoutCheck = inspectLayoutSafety(doc);
      var info = describeDomElement(target);
      state.selector = info.selector;
      state.elementLabel = info.elementLabel;
      state.sourceLoc = info.sourceLoc || '';
      state.autoLocation = info.elementLabel || currentAutoLocation();
      var dataUrl = layoutCheck.safe ? buildSyntheticSnapshot(info) : '';
      if (dataUrl && state.attachments.length < MAX_SHOTS) {
        state.attachments.push({label: info.elementLabel || 'element', dataUrl: dataUrl, width: 840, height: 480});
      }
      openModal();
      renderShots();
    }

    fab.addEventListener('click', openModal);
    closeBtn.addEventListener('click', closeModal);
    descInput.addEventListener('input', refreshUi);

    fileInput.addEventListener('change', function onFile() {
      var f = fileInput.files && fileInput.files[0];
      fileInput.value = '';
      if (!f || !/^image\/(png|jpeg|jpg|webp|gif)$/i.test(f.type) || state.attachments.length >= MAX_SHOTS) return;
      var reader = new FileReader();
      reader.addEventListener('load', function onRead() {
        if (typeof reader.result === 'string') {
          state.attachments.push({label: f.name || 'image.png', dataUrl: reader.result, width: 0, height: 0});
          renderShots();
        }
      });
      reader.readAsDataURL(f);
    });

    voiceBtn.addEventListener('click', function onVoice() {
      var SR = win.SpeechRecognition || win.webkitSpeechRecognition;
      if (!SR) {
        statusEl.className = 'cfx-status cfx-err';
        statusEl.textContent = '当前浏览器不支持原生语音识别，可直接文字输入';
        return;
      }
      var rec = new SR();
      rec.lang = 'zh-CN';
      rec.interimResults = false;
      rec.onresult = function onRes(e) {
        var txt = String((e && e.results && e.results[0] && e.results[0][0] && e.results[0][0].transcript) || '').trim();
        if (txt) {
          descInput.value = descInput.value.trim() ? (descInput.value.trim() + '\n' + txt) : txt;
          refreshUi();
        }
      };
      rec.start();
    });

    pickBtn.addEventListener('click', function startPick() {
      closeModal();
      state.picking = true;
      win.addEventListener('pointermove', onPickMove, true);
      win.addEventListener('click', onPickClick, true);
    });

    submitBtn.addEventListener('click', function onSubmit() {
      var text = descInput.value.trim();
      var clarity = refreshUi();
      if (!text && !state.attachments.length) {
        statusEl.className = 'cfx-status cfx-err';
        statusEl.textContent = '请先填写问题描述';
        return;
      }
      if (!state.kind) {
        statusEl.className = 'cfx-status cfx-err';
        statusEl.textContent = '请先选择分类（Bug / 微调 / 许愿 / 咨询）';
        return;
      }
      if (clarity.blocked) {
        statusEl.className = 'cfx-status cfx-err';
        statusEl.textContent = clarity.advise;
        return;
      }
      submitBtn.disabled = true;
      statusEl.className = 'cfx-status';
      statusEl.textContent = '正在提交…';

      var actorName = typeof cfg.getActorName === 'function' ? cfg.getActorName() : '';
      var scrub = function(v) { return cfg.scrubPii !== false ? scrubPiiAlways(v) : String(v || ''); };
      var safeText = scrub(text);
      var safeAttachments = (state.attachments || []).map(function(a) {
        return {label: scrub(a.label || 'screenshot'), dataUrl: a.dataUrl, width: a.width || 0, height: a.height || 0};
      });
      var payload = buildSubmitPayload({
        projectKey: projectKey,
        kind: state.kind,
        isAnon: false,
        enforceSubmitGate: true,
        actorName: scrub(actorName),
        location: scrub(currentAutoLocation()),
        phenomenon: safeText,
        expected: '',
        content: safeText,
        route: scrub(sanitizePathOnly(win.location.pathname)),
        selector: scrub(state.selector),
        elementLabel: scrub(state.elementLabel),
        sourceLoc: state.sourceLoc || '',
        reproSteps: recorder.getSteps(),
        viewport: win.innerWidth + 'x' + win.innerHeight,
        telemetry: getRecentTelemetry(),
        attachments: safeAttachments,
      });

      var headers = {'Content-Type': 'application/json'};
      if (cfg.authToken) headers.Authorization = 'Bearer ' + cfg.authToken;

      win.fetch(apiBase + '/api/tickets', {
        method: 'POST',
        headers: headers,
        credentials: 'include',
        body: JSON.stringify(payload),
      }).then(function onRes(resp) {
        return resp.text().then(function onText(rawText) {
          var data = null;
          try { data = rawText ? JSON.parse(rawText) : null; } catch (_e) { data = null; }
          if (!resp.ok) {
            var errMsg = (data && typeof data.error === 'string' && data.error)
              || (data && data.error && typeof data.error.message === 'string' && data.error.message)
              || (data && typeof data.message === 'string' && data.message)
              || ('HTTP ' + resp.status);
            throw new Error(errMsg);
          }
          var code = (data && data.ticket && data.ticket.code) || 'OK';
          return win.fetch(apiBase + '/api/tickets/' + encodeURIComponent(code), {
            headers: cfg.authToken ? {Authorization: 'Bearer ' + cfg.authToken} : {},
            credentials: 'include',
          }).then(function onVerify(vResp) {
            var verifiedSuffix = vResp && vResp.ok ? '（已读回核验）' : '';
            statusEl.className = 'cfx-status';
            statusEl.textContent = '已提报：' + code + verifiedSuffix;
            descInput.value = '';
            state.kind = '';
            state.selector = '';
            state.elementLabel = '';
            state.sourceLoc = '';
            state.autoLocation = '';
            state.attachments = [];
            renderShots();
            if (typeof cfg.onSubmitted === 'function') cfg.onSubmitted(data.ticket || data);
          });
        });
      }).catch(function onErr(err) {
        statusEl.className = 'cfx-status cfx-err';
        statusEl.textContent = '提交失败：' + String(err && err.message || err);
      }).finally(function onDone() {
        refreshUi();
      });
    });

    function destroy() {
      telemetryBuffer.apiErrors.length = 0;
      telemetryBuffer.consoleErrors.length = 0;
      win.removeEventListener('pointermove', onPickMove, true);
      win.removeEventListener('click', onPickClick, true);
      win.removeEventListener('click', onDocRecordClick, true);
      if (fab.parentNode) fab.parentNode.removeChild(fab);
      if (backdrop.parentNode) backdrop.parentNode.removeChild(backdrop);
      if (aimBox.parentNode) aimBox.parentNode.removeChild(aimBox);
    }

    return {openModal: openModal, closeModal: closeModal, destroy: destroy, getRecentTelemetry: getRecentTelemetry, recorder: recorder};
  }

  var api = {
    MAX_SHOTS: MAX_SHOTS,
    MAX_DIM: MAX_DIM,
    MAX_REPRO_STEPS: MAX_REPRO_STEPS,
    MAX_REPRO_MS: MAX_REPRO_MS,
    MAX_SNAPSHOT_NODES: MAX_SNAPSHOT_NODES,
    MIN_SUBMIT_SCORE: MIN_SUBMIT_SCORE,
    TARGET_WAV_SAMPLE_RATE: TARGET_WAV_SAMPLE_RATE,
    ANNOTATION_TOOLS: ANNOTATION_TOOLS,
    ANNOTATION_COLORS: ANNOTATION_COLORS,
    ANNOTATION_SIZES: ANNOTATION_SIZES,
    sanitizePathOnly: sanitizePathOnly,
    maskSensitiveText: maskSensitiveText,
    maskActionLabel: maskActionLabel,
    suggestCategory: suggestCategory,
    buildAutoTicketTitle: buildAutoTicketTitle,
    evaluateDraftClarity: evaluateDraftClarity,
    computeArrowGeometry: computeArrowGeometry,
    computeMosaicCells: computeMosaicCells,
    renderAnnotationsOnContext: renderAnnotationsOnContext,
    describeDomElement: describeDomElement,
    createReproductionRecorder: createReproductionRecorder,
    encodePcm16MonoWav: encodePcm16MonoWav,
    validatePcm16MonoWavHeader: validatePcm16MonoWavHeader,
    inspectLayoutSafety: inspectLayoutSafety,
    buildSubmitPayload: buildSubmitPayload,
    getRecentTelemetry: getRecentTelemetry,
    mount: mount,
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    globalScope.CofixSDK = api;
  }
})(typeof globalThis !== 'undefined' ? globalThis : window);
