package com.openminis.app.browser

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic budgets and bounds for the Phase A agent browser snapshot.
 * Kept free of Android framework types so both JVM unit tests and Node JS tests
 * can verify the exact contracts.
 */
object BrowserSnapshotConfig {
    const val DEFAULT_MAX_DEPTH = 6
    const val MIN_MAX_DEPTH = 1
    const val MAX_MAX_DEPTH = 12
    const val MAX_INTERACTIVE = 60
    const val MAX_TREE_LINES = 80
    const val MAX_DOM_VISITS = 2500
    const val MAX_NAME_LEN = 80
    const val MAX_VALUE_LEN = 60
    const val MAX_HREF_LEN = 160
    const val MAX_TEXT_LEN = 100
    const val MAX_IFRAME_DEPTH = 1
    const val MAX_IFRAME_SCAN = 20
    const val MAX_SCRIPT_SCAN = 30
    const val MAX_OUTPUT_CHARS = 24_000
    const val PROBE_TIMEOUT_MS = 120
    const val NATIVE_PROBE_DEADLINE_MS = 450L
    const val COORD_SPACE = "viewport_css_px"
}

/**
 * Tracks issued snapshot IDs and per-tab active snapshot state in Kotlin so
 * `click_ref` / `type_ref` fail explicitly on stale, cross-tab, or
 * post-navigation refs without ever falling back to physical screen coordinates
 * or index/position guessing.
 */
object SnapshotRefRegistry {

    data class ActiveSnapshot(
        val id: String,
        val managerToken: Long,
        val navGen: Long,
        val url: String?,
    )

    sealed class RefValidation {
        data class Valid(
            val snapshotId: String,
            val ref: String,
            val expectedUrl: String?,
        ) : RefValidation()

        data class Invalid(val message: String) : RefValidation()
    }

    private const val MAX_HISTORY = 256
    private val nextSeq = AtomicLong(0L)
    private val nextManagerSeq = AtomicLong(0L)
    private val ownerLock = Any()
    private val snapshotOwners = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_HISTORY
    }
    private val snapshotTabIds = ConcurrentHashMap<String, Int>()

    private val REF_PATTERN = Regex("""^(s\d+)-e([1-9]\d*)$""")

    fun nextManagerToken(): Long = nextManagerSeq.incrementAndGet()

    fun issueSnapshotId(managerToken: Long, tabId: Int? = null): String {
        val id = "s${nextSeq.incrementAndGet()}"
        synchronized(ownerLock) {
            snapshotOwners[id] = managerToken
        }
        if (tabId != null) {
            snapshotTabIds[id] = tabId
        }
        return id
    }

    fun parseRef(ref: String?): Pair<String, String>? {
        val trimmed = ref?.trim() ?: return null
        val match = REF_PATTERN.matchEntire(trimmed) ?: return null
        return match.groupValues[1] to trimmed
    }

    fun validateRef(
        actionName: String,
        ref: String?,
        managerToken: Long,
        active: ActiveSnapshot?,
        currentNavGen: Long,
        currentUrl: String?,
    ): RefValidation {
        if (ref.isNullOrBlank()) {
            return RefValidation.Invalid("$actionName requires 'ref'")
        }
        val parsed = parseRef(ref)
            ?: return RefValidation.Invalid(
                "Invalid ref '${ref.trim()}'. Expected a snapshot ref like 's1-e1' returned by 'snapshot'.",
            )
        val (snapshotId, normalizedRef) = parsed
        val ownerToken = synchronized(ownerLock) { snapshotOwners[snapshotId] }

        if (ownerToken != null && ownerToken != managerToken) {
            return RefValidation.Invalid(
                "Ref '$normalizedRef' belongs to another browser tab. Run 'snapshot' on the target tab first.",
            )
        }
        if (active == null) {
            return RefValidation.Invalid(
                "No active snapshot on this tab for ref '$normalizedRef'. Run 'snapshot' first.",
            )
        }
        if (active.id != snapshotId) {
            return RefValidation.Invalid(
                "Ref '$normalizedRef' is stale (superseded by snapshot '${active.id}'). Run 'snapshot' again.",
            )
        }
        if (active.navGen != currentNavGen) {
            return RefValidation.Invalid(
                "Ref '$normalizedRef' expired after page navigation or reload. Run 'snapshot' again.",
            )
        }
        if (active.url != null && currentUrl != null && active.url != currentUrl) {
            return RefValidation.Invalid(
                "Ref '$normalizedRef' expired because the page URL changed (${active.url} -> $currentUrl). Run 'snapshot' again.",
            )
        }
        return RefValidation.Valid(snapshotId = snapshotId, ref = normalizedRef, expectedUrl = active.url)
    }
}

/**
 * Isolated JavaScript generator and formatter for Phase A `snapshot`,
 * `click_ref`, and `type_ref`.
 *
 * Security & robustness guarantees:
 * - Runs inside an isolated IIFE without attaching any snapshot tree or
 *   globals to `window` or `document` (ref lookup uses a non-enumerable
 *   `Symbol.for` WeakRef store on `document` holding only element references).
 * - Strictly read-only observation: never spoofs `visibilityState`, `hasFocus`,
 *   or native User-Agent, and never attempts to solve or bypass challenges.
 * - Safe against null/throwing DOM nodes, Shadow DOM access errors, and
 *   cross-origin iframe SecurityErrors.
 * - Strict bounds on visited DOM nodes, depth, interactive count, tree lines,
 *   field lengths, and total output characters.
 * - Redacts `input[type=password]` values and sanitizes `href` schemes/credentials.
 */
object BrowserSnapshotJS {

    fun jsStringLiteral(s: String): String =
        JSONObject.quote(s)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    /**
     * Bounded read-only lifecycle probe measuring foreground visibility, focus,
     * clock source, and rAF activity over up to [timeoutMs] ms.
     * Falls back honestly to `"unknown"` when APIs or clocks are absent.
     */
    fun probeScript(timeoutMs: Int = BrowserSnapshotConfig.PROBE_TIMEOUT_MS): String {
        val cappedTimeout = timeoutMs.coerceIn(20, 400)
        return """
            (function() {
                var vis = (typeof document !== 'undefined' && typeof document.visibilityState === 'string') ? document.visibilityState : 'unknown';
                var hid = (typeof document !== 'undefined' && typeof document.hidden === 'boolean') ? document.hidden : null;
                var foc = 'unknown';
                try {
                    if (typeof document !== 'undefined' && typeof document.hasFocus === 'function') {
                        foc = Boolean(document.hasFocus());
                    }
                } catch (_) { foc = 'unknown'; }
                var rs = (typeof document !== 'undefined' && typeof document.readyState === 'string') ? document.readyState : 'unknown';
                var clockSource = 'unknown';
                var nowFn = null;
                try {
                    if (typeof performance !== 'undefined' && performance && typeof performance.now === 'function') {
                        clockSource = 'performance.now';
                        nowFn = function() { return performance.now(); };
                    } else if (typeof Date !== 'undefined' && typeof Date.now === 'function') {
                        clockSource = 'Date.now';
                        nowFn = function() { return Date.now(); };
                    }
                } catch (_) { clockSource = 'unknown'; nowFn = null; }

                function buildPayload(rafStatus, rafCount, elapsedMs) {
                    return JSON.stringify({
                        visibility: {
                            visibilityState: vis,
                            hidden: hid,
                            hasFocus: foc,
                            readyState: rs
                        },
                        raf: {
                            status: rafStatus,
                            count: rafCount,
                            elapsedMs: elapsedMs,
                            clockSource: clockSource
                        }
                    });
                }

                if (typeof Promise !== 'function' || typeof requestAnimationFrame !== 'function' || typeof setTimeout !== 'function') {
                    var fallback = buildPayload('unknown', null, null);
                    return typeof Promise === 'function' ? Promise.resolve(fallback) : fallback;
                }

                return new Promise(function(resolve) {
                    var done = false;
                    var count = 0;
                    var started = nowFn ? nowFn() : null;
                    var timer = null;

                    function finish() {
                        if (done) return;
                        done = true;
                        try { if (timer !== null && typeof clearTimeout === 'function') clearTimeout(timer); } catch (_) {}
                        var elapsed = null;
                        if (started !== null && nowFn) {
                            try { elapsed = Math.max(0, Math.round(nowFn() - started)); } catch (_) { elapsed = null; }
                        }
                        var status = count > 0 ? 'active' : 'stalled_or_throttled';
                        resolve(buildPayload(status, count, elapsed));
                    }

                    try {
                        timer = setTimeout(finish, $cappedTimeout);
                    } catch (_) {
                        finish();
                        return;
                    }

                    function tick() {
                        if (done) return;
                        count++;
                        if (count >= 3) {
                            finish();
                            return;
                        }
                        try {
                            requestAnimationFrame(tick);
                        } catch (_) {
                            finish();
                        }
                    }

                    try {
                        requestAnimationFrame(tick);
                    } catch (_) {
                        done = true;
                        try { if (timer !== null && typeof clearTimeout === 'function') clearTimeout(timer); } catch (_) {}
                        resolve(buildPayload('unknown', null, null));
                    }
                });
            })()
        """.trimIndent()
    }

    /**
     * Generates the synchronous, guarded snapshot IIFE returning a JSON string.
     */
    fun snapshot(
        snapshotId: String,
        selector: String? = null,
        maxDepth: Int? = null,
        probeJson: String? = null,
    ): String {
        val depthLimit = (maxDepth ?: BrowserSnapshotConfig.DEFAULT_MAX_DEPTH)
            .coerceIn(BrowserSnapshotConfig.MIN_MAX_DEPTH, BrowserSnapshotConfig.MAX_MAX_DEPTH)
        val snapIdLit = jsStringLiteral(snapshotId)
        val selectorLit = selector?.let { jsStringLiteral(it) } ?: "null"
        val probeLit = probeJson?.let { raw ->
            runCatching { JSONObject(raw).toString() }.getOrNull()
        } ?: "null"

        val iife = """
(function() {
    var SNAP_ID = $snapIdLit;
    var TARGET_SEL = $selectorLit;
    var PROBE_DATA = $probeLit;
    var MAX_DEPTH = $depthLimit;
    var MAX_INTERACTIVE = ${BrowserSnapshotConfig.MAX_INTERACTIVE};
    var MAX_TREE_LINES = ${BrowserSnapshotConfig.MAX_TREE_LINES};
    var MAX_DOM_VISITS = ${BrowserSnapshotConfig.MAX_DOM_VISITS};
    var MAX_NAME_LEN = ${BrowserSnapshotConfig.MAX_NAME_LEN};
    var MAX_VALUE_LEN = ${BrowserSnapshotConfig.MAX_VALUE_LEN};
    var MAX_HREF_LEN = ${BrowserSnapshotConfig.MAX_HREF_LEN};
    var MAX_TEXT_LEN = ${BrowserSnapshotConfig.MAX_TEXT_LEN};
    var MAX_IFRAME_DEPTH = ${BrowserSnapshotConfig.MAX_IFRAME_DEPTH};
    var MAX_IFRAME_SCAN = ${BrowserSnapshotConfig.MAX_IFRAME_SCAN};
    var MAX_SCRIPT_SCAN = ${BrowserSnapshotConfig.MAX_SCRIPT_SCAN};
    var MAX_OUTPUT_CHARS = ${BrowserSnapshotConfig.MAX_OUTPUT_CHARS};
    var REF_STORE_KEY = '__openminis_snapshot_refs_v1__';

    function safeGet(fn, fallback) {
        try { return fn(); } catch (_) { return fallback; }
    }

    function cleanStr(s, maxLen) {
        if (s === null || s === undefined) return '';
        var out = String(s).replace(/\s+/g, ' ').trim();
        if (maxLen && out.length > maxLen) {
            return out.slice(0, Math.max(0, maxLen - 1)) + '…';
        }
        return out;
    }

    function attr(el, name) {
        return safeGet(function() {
            if (!el || typeof el.getAttribute !== 'function') return null;
            return el.getAttribute(name);
        }, null);
    }

    function hasAttr(el, name) {
        return safeGet(function() {
            if (!el) return false;
            if (typeof el.hasAttribute === 'function') return Boolean(el.hasAttribute(name));
            return attr(el, name) !== null;
        }, false);
    }

    function tagOf(el) {
        return safeGet(function() {
            return el && (el.tagName || el.nodeName) ? String(el.tagName || el.nodeName).toLowerCase() : '';
        }, '');
    }

    function winOf(el) {
        return safeGet(function() {
            return (el && el.ownerDocument && el.ownerDocument.defaultView) || window;
        }, window);
    }

    function numOr(v, fb) {
        return typeof v === 'number' && !isNaN(v) && isFinite(v) ? v : fb;
    }

    function rectOf(el, offsetX, offsetY) {
        var r = safeGet(function() {
            return el && typeof el.getBoundingClientRect === 'function' ? el.getBoundingClientRect() : null;
        }, null);
        if (!r) return null;
        var rx = numOr(r.x, numOr(r.left, 0)) + (offsetX || 0);
        var ry = numOr(r.y, numOr(r.top, 0)) + (offsetY || 0);
        var rw = numOr(r.width, 0);
        var rh = numOr(r.height, 0);
        return {
            x: Math.round(rx),
            y: Math.round(ry),
            w: Math.round(rw),
            h: Math.round(rh)
        };
    }

    function computedStyleOf(el) {
        return safeGet(function() {
            var w = winOf(el);
            return w && typeof w.getComputedStyle === 'function' ? w.getComputedStyle(el) : null;
        }, null);
    }

    function isStyleHidden(el, st) {
        if (!el) return true;
        if (safeGet(function() { return Boolean(el.hidden); }, false) || hasAttr(el, 'hidden')) return true;
        if (!st) return false;
        if (st.display === 'none') return true;
        if (st.visibility === 'hidden' || st.visibility === 'collapse') return true;
        if (st.opacity !== undefined && st.opacity !== '' && parseFloat(st.opacity) < 0.05) return true;
        return false;
    }

    function isBoxVisible(el, rect, st) {
        if (isStyleHidden(el, st)) return false;
        if (!rect) return false;
        return rect.w >= 2 && rect.h >= 2;
    }

    function sanitizeHref(rawHref) {
        if (!rawHref) return null;
        var s = String(rawHref).replace(/[\u0000-\u001f\u007f]/g, '').trim();
        if (!s) return null;
        var lower = s.toLowerCase();
        if (lower.indexOf('javascript:') === 0) return '[javascript:]';
        if (lower.indexOf('data:') === 0) return '[data:]';
        if (lower.indexOf('vbscript:') === 0) return '[vbscript:]';
        if (lower.indexOf('http://') === 0 || lower.indexOf('https://') === 0 || lower.indexOf('minis://') === 0) {
            try {
                if (typeof URL === 'function') {
                    var u = new URL(s);
                    if (u.username || u.password) {
                        u.username = '';
                        u.password = '';
                    }
                    s = u.toString();
                }
            } catch (_) {}
        }
        return cleanStr(s, MAX_HREF_LEN);
    }

    function inputTypeOf(el) {
        var t = safeGet(function() { return el.type; }, null) || attr(el, 'type') || 'text';
        return String(t).toLowerCase();
    }

    function roleOf(el, tag) {
        var r = attr(el, 'role');
        if (r) return cleanStr(r.split(/\s+/)[0].toLowerCase(), 32);
        if (tag === 'input') {
            var ty = inputTypeOf(el);
            if (ty === 'checkbox') return 'checkbox';
            if (ty === 'radio') return 'radio';
            if (ty === 'submit' || ty === 'button' || ty === 'reset') return 'button';
            if (ty === 'search') return 'searchbox';
            if (ty === 'range') return 'slider';
            return 'textbox';
        }
        var map = {
            a: 'link',
            button: 'button',
            textarea: 'textbox',
            select: 'combobox',
            summary: 'button',
            img: 'img',
            h1: 'heading', h2: 'heading', h3: 'heading', h4: 'heading', h5: 'heading', h6: 'heading',
            nav: 'navigation',
            main: 'main',
            form: 'form',
            header: 'banner',
            footer: 'contentinfo',
            aside: 'complementary',
            section: 'region',
            article: 'article',
            dialog: 'dialog',
            ul: 'list', ol: 'list',
            li: 'listitem',
            table: 'table',
            iframe: 'iframe'
        };
        return map[tag] || tag;
    }

    function labelFromIds(el, idsStr) {
        var doc = safeGet(function() { return el.ownerDocument; }, null) || document;
        if (!doc || typeof doc.getElementById !== 'function') return '';
        var parts = String(idsStr).trim().split(/\s+/).slice(0, 4);
        var out = [];
        for (var i = 0; i < parts.length; i++) {
            var target = safeGet(function() { return doc.getElementById(parts[i]); }, null);
            if (target) {
                var txt = cleanStr(safeGet(function() { return target.innerText || target.textContent; }, ''), MAX_NAME_LEN);
                if (txt) out.push(txt);
            }
        }
        return cleanStr(out.join(' '), MAX_NAME_LEN);
    }

    function nameOf(el, tag) {
        var ariaLabel = attr(el, 'aria-label');
        if (ariaLabel && cleanStr(ariaLabel, MAX_NAME_LEN)) return cleanStr(ariaLabel, MAX_NAME_LEN);
        var labelledBy = attr(el, 'aria-labelledby');
        if (labelledBy) {
            var lb = labelFromIds(el, labelledBy);
            if (lb) return lb;
        }
        var alt = attr(el, 'alt');
        if (alt && cleanStr(alt, MAX_NAME_LEN)) return cleanStr(alt, MAX_NAME_LEN);
        var titleAttr = attr(el, 'title');
        if (titleAttr && cleanStr(titleAttr, MAX_NAME_LEN)) return cleanStr(titleAttr, MAX_NAME_LEN);
        if (tag === 'input' || tag === 'textarea') {
            var ph = safeGet(function() { return el.placeholder; }, null) || attr(el, 'placeholder');
            if (ph && cleanStr(ph, MAX_NAME_LEN)) return cleanStr(ph, MAX_NAME_LEN);
            if (tag === 'input') {
                var ty = inputTypeOf(el);
                if (ty === 'submit' || ty === 'button' || ty === 'reset') {
                    var btnVal = safeGet(function() { return el.value; }, '');
                    if (btnVal) return cleanStr(btnVal, MAX_NAME_LEN);
                }
            }
            return '';
        }
        if (tag === 'select') {
            var selText = safeGet(function() {
                if (el.options && el.selectedIndex >= 0 && el.options[el.selectedIndex]) {
                    return el.options[el.selectedIndex].text || el.options[el.selectedIndex].label || '';
                }
                return '';
            }, '');
            if (selText) return cleanStr(selText, MAX_NAME_LEN);
        }
        var rawText = safeGet(function() { return el.innerText; }, null);
        if (!rawText) rawText = safeGet(function() { return el.textContent; }, '');
        return cleanStr(rawText, MAX_NAME_LEN);
    }

    function isDisabled(el) {
        if (safeGet(function() { return Boolean(el.disabled); }, false)) return true;
        return attr(el, 'aria-disabled') === 'true';
    }

    var INTERACTIVE_ROLES = {
        button: 1, link: 1, textbox: 1, searchbox: 1, combobox: 1,
        checkbox: 1, radio: 1, 'switch': 1, tab: 1, menuitem: 1, option: 1, slider: 1
    };

    function isInteractive(el, tag, role) {
        if (tag === 'input' && inputTypeOf(el) === 'hidden') return false;
        if (tag === 'button' || tag === 'input' || tag === 'select' || tag === 'textarea' || tag === 'summary') return true;
        if (tag === 'a' && (hasAttr(el, 'href') || INTERACTIVE_ROLES[role])) return true;
        if (INTERACTIVE_ROLES[role]) return true;
        if (hasAttr(el, 'onclick')) return true;
        if (safeGet(function() { return Boolean(el.isContentEditable); }, false)) return true;
        var ce = attr(el, 'contenteditable');
        if (ce === '' || ce === 'true') return true;
        var ti = attr(el, 'tabindex');
        if (ti !== null && ti !== '' && String(ti).trim() !== '-1' && !isNaN(parseInt(ti, 10))) return true;
        return false;
    }

    var LANDMARK_ROLES = {
        navigation: 1, main: 1, form: 1, banner: 1, contentinfo: 1,
        complementary: 1, region: 1, article: 1, dialog: 1, heading: 1, list: 1, table: 1
    };

    var SKIP_TAGS = {
        script: 1, style: 1, noscript: 1, template: 1, meta: 1, link: 1, head: 1
    };

    function ownDirectText(el) {
        var nodes = safeGet(function() { return el.childNodes; }, null);
        if (!nodes || !nodes.length) return '';
        var chunks = [];
        for (var i = 0; i < nodes.length && i < 64; i++) {
            var n = nodes[i];
            if (n && n.nodeType === 3 && n.textContent) {
                chunks.push(n.textContent);
            }
        }
        return cleanStr(chunks.join(' '), MAX_TEXT_LEN);
    }

    function readFieldState(el, tag, outObj) {
        if (tag !== 'input' && tag !== 'textarea' && tag !== 'select') return;
        if (tag === 'input') {
            var ty = inputTypeOf(el);
            outObj.inputType = ty;
            if (ty === 'checkbox' || ty === 'radio') {
                outObj.checked = safeGet(function() { return Boolean(el.checked); }, false);
                return;
            }
            var rawVal = safeGet(function() { return el.value; }, '');
            if (ty === 'password') {
                if (rawVal && String(rawVal).length > 0) {
                    outObj.value = '[redacted]';
                    outObj.hasValue = true;
                } else {
                    outObj.hasValue = false;
                }
                return;
            }
            if (rawVal !== undefined && rawVal !== null && String(rawVal).length > 0) {
                outObj.value = cleanStr(String(rawVal), MAX_VALUE_LEN);
            }
            return;
        }
        if (tag === 'textarea') {
            var tv = safeGet(function() { return el.value; }, '');
            if (tv !== undefined && tv !== null && String(tv).length > 0) {
                outObj.value = cleanStr(String(tv), MAX_VALUE_LEN);
            }
            return;
        }
        if (tag === 'select') {
            var sv = safeGet(function() { return el.value; }, '');
            if (sv !== undefined && sv !== null && String(sv).length > 0) {
                outObj.value = cleanStr(String(sv), MAX_VALUE_LEN);
            }
        }
    }

    function currentProbeData() {
        if (PROBE_DATA && typeof PROBE_DATA === 'object') return PROBE_DATA;
        var vis = (typeof document !== 'undefined' && typeof document.visibilityState === 'string') ? document.visibilityState : 'unknown';
        var hid = (typeof document !== 'undefined' && typeof document.hidden === 'boolean') ? document.hidden : null;
        var foc = 'unknown';
        try {
            if (typeof document !== 'undefined' && typeof document.hasFocus === 'function') foc = Boolean(document.hasFocus());
        } catch (_) { foc = 'unknown'; }
        var rs = (typeof document !== 'undefined' && typeof document.readyState === 'string') ? document.readyState : 'unknown';
        var clockSource = 'unknown';
        try {
            if (typeof performance !== 'undefined' && performance && typeof performance.now === 'function') clockSource = 'performance.now';
            else if (typeof Date !== 'undefined' && typeof Date.now === 'function') clockSource = 'Date.now';
        } catch (_) { clockSource = 'unknown'; }
        return {
            visibility: { visibilityState: vis, hidden: hid, hasFocus: foc, readyState: rs },
            raf: { status: 'unknown', count: null, elapsedMs: null, clockSource: clockSource }
        };
    }

    var scopedRoot = null;
    if (TARGET_SEL !== null) {
        if (typeof TARGET_SEL !== 'string' || !TARGET_SEL.trim()) {
            return JSON.stringify({ error: 'Invalid selector: selector must be a non-empty string' });
        }
        try {
            scopedRoot = document.querySelector(TARGET_SEL);
        } catch (selErr) {
            return JSON.stringify({ error: 'Invalid selector: ' + ((selErr && selErr.message) || String(selErr)) });
        }
        if (!scopedRoot) {
            return JSON.stringify({ error: 'Element not found: ' + TARGET_SEL });
        }
    }

    // Viewport-relative rects are only meaningful together with the scroll
    // offsets sampled in this same pass (read-only; never scrolls the page).
    var scrollX = numOr(safeGet(function() { return window.scrollX; }, null), numOr(safeGet(function() { return window.pageXOffset; }, 0), 0));
    var scrollY = numOr(safeGet(function() { return window.scrollY; }, null), numOr(safeGet(function() { return window.pageYOffset; }, 0), 0));
    var vpW = numOr(safeGet(function() { return window.innerWidth; }, 0), 0);
    var vpH = numOr(safeGet(function() { return window.innerHeight; }, 0), 0);
    var docUrl = safeGet(function() { return String(location.href || ''); }, '');
    var docTitle = safeGet(function() { return String(document.title || ''); }, '');
    var contentType = safeGet(function() { return String(document.contentType || ''); }, '');
    var readyState = safeGet(function() { return String(document.readyState || 'unknown'); }, 'unknown');
    var probe = currentProbeData();

    var interactive = [];
    var tree = [];
    var refStore = Object.create(null);
    var domVisited = 0;
    var domBudgetHit = false;
    var interactiveTruncated = false;
    var treeTruncated = false;
    var crossOriginIframes = 0;

    function pushTreeLine(depth, line) {
        if (tree.length >= MAX_TREE_LINES) {
            treeTruncated = true;
            return false;
        }
        var indent = '';
        for (var i = 0; i < depth; i++) indent += '  ';
        tree.push(indent + line);
        return true;
    }

    function walkElement(el, depth, iframeDepth, offsetX, offsetY) {
        if (!el || el.nodeType !== 1) return;
        if (domVisited >= MAX_DOM_VISITS) {
            domBudgetHit = true;
            return;
        }
        domVisited++;

        var tag = tagOf(el);
        if (!tag || SKIP_TAGS[tag]) return;

        var st = computedStyleOf(el);
        if (isStyleHidden(el, st)) return;

        var isContents = st && st.display === 'contents';
        var rect = isContents ? null : rectOf(el, offsetX, offsetY);
        var boxVis = !isContents && isBoxVisible(el, rect, st);

        var role = roleOf(el, tag);
        var interactiveNode = boxVis && isInteractive(el, tag, role);
        var assignedRef = null;

        if (interactiveNode) {
            if (interactive.length < MAX_INTERACTIVE) {
                var idx = interactive.length + 1;
                assignedRef = SNAP_ID + '-e' + idx;
                var nm = nameOf(el, tag);
                var dis = isDisabled(el);
                var inVp = (vpW > 0 && vpH > 0 && rect)
                    ? (rect.w > 0 && rect.h > 0 && rect.x + rect.w > 0 && rect.x < vpW && rect.y + rect.h > 0 && rect.y < vpH)
                    : null;
                var entry = {
                    ref: assignedRef,
                    tag: tag,
                    role: role,
                    name: nm,
                    rect: rect,
                    disabled: dis
                };
                if (inVp !== null) entry.inViewport = inVp;
                if (tag === 'a') {
                    var hrefRaw = safeGet(function() { return el.href; }, null) || attr(el, 'href');
                    var safeHref = sanitizeHref(hrefRaw);
                    if (safeHref) entry.href = safeHref;
                }
                readFieldState(el, tag, entry);
                interactive.push(entry);
                try {
                    refStore[assignedRef] = (typeof WeakRef === 'function') ? new WeakRef(el) : el;
                } catch (_) {
                    refStore[assignedRef] = el;
                }
            } else {
                interactiveTruncated = true;
            }
        }

        if (tag === 'iframe') {
            var frameSrc = sanitizeHref(safeGet(function() { return el.src; }, null) || attr(el, 'src'));
            var frameDoc = null;
            var frameAccessErr = false;
            try {
                frameDoc = el.contentDocument || (el.contentWindow && el.contentWindow.document) || null;
                if (frameDoc) {
                    // Trigger cross-origin SecurityError check on documentElement access.
                    var _probeDocEl = frameDoc.documentElement;
                    if (!_probeDocEl) frameDoc = null;
                }
            } catch (_) {
                frameAccessErr = true;
                frameDoc = null;
            }
            if (frameAccessErr) {
                crossOriginIframes++;
                if (depth <= MAX_DEPTH) {
                    pushTreeLine(depth, '[iframe cross-origin]' + (frameSrc ? ' ' + frameSrc : ''));
                }
                return;
            }
            if (depth <= MAX_DEPTH) {
                pushTreeLine(depth, '[iframe]' + (frameSrc ? ' ' + frameSrc : ''));
            }
            if (frameDoc && iframeDepth < MAX_IFRAME_DEPTH && depth < MAX_DEPTH) {
                var fRoot = safeGet(function() { return frameDoc.body || frameDoc.documentElement; }, null);
                if (fRoot && rect) {
                    walkChildren(fRoot, depth + 1, iframeDepth + 1, rect.x, rect.y);
                }
            }
            return;
        }

        var emittedLine = false;
        var nextDepth = depth;
        if (depth <= MAX_DEPTH && boxVis) {
            if (interactiveNode) {
                var iName = nameOf(el, tag);
                var suffix = isDisabled(el) ? ' (disabled)' : '';
                var refTag = assignedRef ? ' ref=' + assignedRef : '';
                pushTreeLine(depth, '[' + role + refTag + '] "' + iName + '"' + suffix);
                emittedLine = true;
            } else if (tag !== 'svg') {
                var own = ownDirectText(el);
                if (LANDMARK_ROLES[role]) {
                    var lLabel = (role === 'heading') ? (' "' + (own || nameOf(el, tag)) + '"') : (own ? ' "' + own + '"' : '');
                    pushTreeLine(depth, '[' + role + ']' + lLabel);
                    emittedLine = true;
                } else if (own && own.length > 1) {
                    pushTreeLine(depth, own);
                    emittedLine = true;
                }
            }
        }
        if (emittedLine) nextDepth = depth + 1;

        if (tag === 'svg') return;
        if (nextDepth <= MAX_DEPTH + 2) {
            var sr = safeGet(function() { return el.shadowRoot; }, null);
            if (sr) {
                walkChildren(sr, nextDepth, iframeDepth, offsetX, offsetY);
            }
            walkChildren(el, nextDepth, iframeDepth, offsetX, offsetY);
        }
    }

    function walkChildren(container, depth, iframeDepth, offsetX, offsetY) {
        if (!container || domBudgetHit) return;
        var kids = safeGet(function() { return container.children; }, null);
        if (!kids || !kids.length) return;
        for (var i = 0; i < kids.length; i++) {
            if (domVisited >= MAX_DOM_VISITS) {
                domBudgetHit = true;
                return;
            }
            walkElement(kids[i], depth, iframeDepth, offsetX, offsetY);
        }
    }

    var bodyEl = safeGet(function() { return document.body; }, null);
    var docEl = safeGet(function() { return document.documentElement; }, null);

    if (scopedRoot) {
        walkElement(scopedRoot, 0, 0, 0, 0);
    } else if (bodyEl) {
        walkChildren(bodyEl, 0, 0, 0, 0);
    }

    // Persist ref store invisibly via non-enumerable Symbol on document (no global tree).
    if (typeof Symbol === 'function' && typeof document !== 'undefined' && document) {
        try {
            var sym = Symbol.for(REF_STORE_KEY);
            Object.defineProperty(document, sym, {
                value: { id: SNAP_ID, url: docUrl, refs: refStore },
                enumerable: false,
                configurable: true,
                writable: true
            });
        } catch (_) {}
    }

    // Read-only page status & multi-signal botChallenge assessment.
    var rawBodyText = '';
    if (scopedRoot) {
        rawBodyText = safeGet(function() { return scopedRoot.innerText || scopedRoot.textContent || ''; }, '');
    } else if (bodyEl) {
        rawBodyText = safeGet(function() { return bodyEl.innerText || bodyEl.textContent || ''; }, '');
    } else if (docEl) {
        rawBodyText = safeGet(function() { return docEl.innerText || docEl.textContent || ''; }, '');
    }
    var collapsedText = cleanStr(rawBodyText, 4000);
    var visibleTextLen = collapsedText.length;

    var strongDomSignals = [];
    var interstitialTextSignals = [];
    var errorSignals = [];

    function addUnique(arr, val) {
        if (arr.indexOf(val) < 0) arr.push(val);
    }

    function queryExists(sel) {
        return Boolean(safeGet(function() { return document.querySelector(sel); }, null));
    }

    if (queryExists('#cf-challenge-running, #challenge-form, #challenge-stage, .cf-browser-verification')) {
        addUnique(strongDomSignals, 'dom:cf_challenge');
    }
    if (queryExists('.cf-turnstile, [data-sitekey][class*="turnstile"]')) {
        addUnique(strongDomSignals, 'dom:cf_turnstile');
    }
    if (queryExists('.g-recaptcha, [data-sitekey][class*="recaptcha"]')) {
        addUnique(strongDomSignals, 'dom:recaptcha');
    }
    if (queryExists('.h-captcha, [data-sitekey][class*="h-captcha"]')) {
        addUnique(strongDomSignals, 'dom:hcaptcha');
    }

    var scripts = safeGet(function() { return document.scripts; }, null);
    if (scripts && scripts.length) {
        for (var si = 0; si < scripts.length && si < MAX_SCRIPT_SCAN; si++) {
            var sSrc = String(safeGet(function() { return scripts[si].src || ''; }, '')).toLowerCase();
            if (!sSrc) continue;
            if (sSrc.indexOf('challenges.cloudflare.com') >= 0 || sSrc.indexOf('/cdn-cgi/challenge-platform/') >= 0) {
                addUnique(strongDomSignals, 'script:cloudflare_challenge');
            } else if (sSrc.indexOf('hcaptcha.com') >= 0) {
                addUnique(strongDomSignals, 'script:hcaptcha');
            } else if (sSrc.indexOf('recaptcha') >= 0) {
                addUnique(strongDomSignals, 'script:recaptcha');
            } else if (sSrc.indexOf('awswaf') >= 0) {
                addUnique(strongDomSignals, 'script:awswaf');
            } else if (sSrc.indexOf('perimeterx') >= 0 || sSrc.indexOf('px-cdn') >= 0) {
                addUnique(strongDomSignals, 'script:perimeterx');
            } else if (sSrc.indexOf('_incapsula_resource') >= 0 || sSrc.indexOf('incapsula') >= 0) {
                addUnique(strongDomSignals, 'script:incapsula');
            } else if (sSrc.indexOf('captcha-delivery') >= 0) {
                addUnique(strongDomSignals, 'script:datadome');
            }
        }
    }

    var iframes = safeGet(function() { return document.querySelectorAll('iframe'); }, null);
    if (iframes && iframes.length) {
        for (var fi = 0; fi < iframes.length && fi < MAX_IFRAME_SCAN; fi++) {
            var iSrc = String(safeGet(function() { return iframes[fi].src || ''; }, '')).toLowerCase();
            if (!iSrc) continue;
            if (iSrc.indexOf('challenges.cloudflare.com') >= 0) addUnique(strongDomSignals, 'iframe:cloudflare_challenge');
            else if (iSrc.indexOf('hcaptcha.com') >= 0) addUnique(strongDomSignals, 'iframe:hcaptcha');
            else if (iSrc.indexOf('recaptcha') >= 0) addUnique(strongDomSignals, 'iframe:recaptcha');
            else if (iSrc.indexOf('captcha-delivery') >= 0) addUnique(strongDomSignals, 'iframe:datadome');
        }
    }

    var titleLower = docTitle.toLowerCase();
    var leadLower = collapsedText.slice(0, 320).toLowerCase();

    if (/^(just a moment|attention required|请稍候)/.test(titleLower) ||
        /(performing security verification|正在进行安全验证|checking your browser before accessing)/.test(leadLower)) {
        addUnique(interstitialTextSignals, 'text:cf_interstitial');
    }
    if (/(verify you are human|complete the security check|bot verification|human verification)/.test(titleLower + ' ' + leadLower)) {
        addUnique(interstitialTextSignals, 'text:human_verification');
    }
    if (/^(access denied|attention required|403 forbidden)/.test(titleLower)) {
        addUnique(errorSignals, 'title:access_denied');
    }
    if (/(\b404 not found\b|\b500 internal server error\b|\b502 bad gateway\b|\b503 service unavailable\b|webpage not available|net::err_)/.test(titleLower + ' ' + leadLower)) {
        addUnique(errorSignals, 'text:http_or_network_error');
    }

    var hasMainContent = visibleTextLen >= 200 || interactive.length >= 5;
    var lowContent = visibleTextLen < 600 && interactive.length <= 6;

    function inferVendor(signals) {
        var joined = signals.join(',');
        if (joined.indexOf('cloudflare') >= 0 || joined.indexOf('cf_') >= 0) return 'cloudflare';
        if (joined.indexOf('awswaf') >= 0 || joined.indexOf('perimeterx') >= 0 || joined.indexOf('incapsula') >= 0 || joined.indexOf('datadome') >= 0) return 'waf_other';
        if (joined.indexOf('hcaptcha') >= 0 || joined.indexOf('recaptcha') >= 0) return 'captcha_widget';
        return null;
    }

    var pageStatus = 'unknown';
    var statusReason = 'unknown';
    var botChallenge = {
        status: 'none',
        confidence: 'none',
        vendor: null,
        blocking: false,
        signals: []
    };

    var allChallengeSignals = strongDomSignals.concat(interstitialTextSignals);

    if (!scopedRoot && !bodyEl) {
        var ctLower = contentType.toLowerCase();
        if (readyState === 'complete' && ctLower && ctLower.indexOf('html') < 0) {
            pageStatus = 'non_html';
            statusReason = 'non_html_document';
        } else {
            pageStatus = 'blank_unconfirmed';
            statusReason = (readyState === 'loading') ? 'loading_no_body' : 'missing_body';
        }
    } else if (hasMainContent) {
        // Real content is present: never misblock based on text keywords.
        pageStatus = 'content';
        statusReason = 'visible_content_present';
        if (strongDomSignals.length > 0) {
            botChallenge = {
                status: 'widget_present',
                confidence: 'medium',
                vendor: inferVendor(strongDomSignals),
                blocking: false,
                signals: strongDomSignals.slice(0, 8)
            };
        }
    } else if (lowContent && strongDomSignals.length >= 1 && (interstitialTextSignals.length >= 1 || strongDomSignals.length >= 2)) {
        pageStatus = 'suspected_challenge';
        statusReason = 'multi_signal_interstitial';
        botChallenge = {
            status: 'suspected',
            confidence: 'high',
            vendor: inferVendor(allChallengeSignals),
            blocking: true,
            signals: allChallengeSignals.slice(0, 8)
        };
    } else if (lowContent && strongDomSignals.length >= 1 && visibleTextLen < 120) {
        pageStatus = 'suspected_challenge';
        statusReason = 'challenge_dom_minimal_content';
        botChallenge = {
            status: 'suspected',
            confidence: 'medium',
            vendor: inferVendor(strongDomSignals),
            blocking: true,
            signals: strongDomSignals.slice(0, 8)
        };
    } else if (lowContent && errorSignals.length >= 1) {
        pageStatus = 'error_page';
        statusReason = errorSignals[0];
        if (allChallengeSignals.length > 0) {
            botChallenge = {
                status: 'suspected',
                confidence: 'low',
                vendor: inferVendor(allChallengeSignals),
                blocking: false,
                signals: allChallengeSignals.concat(errorSignals).slice(0, 8)
            };
        }
    } else if (visibleTextLen === 0 && interactive.length === 0) {
        pageStatus = 'blank_unconfirmed';
        statusReason = (readyState === 'complete') ? 'empty_dom' : 'still_loading';
    } else if (visibleTextLen < 40 && interactive.length <= 1 && allChallengeSignals.length === 0) {
        pageStatus = 'blank_unconfirmed';
        statusReason = 'minimal_unconfirmed_content';
    } else {
        pageStatus = 'content';
        statusReason = (interstitialTextSignals.length > 0) ? 'low_content_single_text_signal_unconfirmed' : 'visible_content_present';
        if (allChallengeSignals.length > 0) {
            botChallenge = {
                status: 'suspected',
                confidence: 'low',
                vendor: inferVendor(allChallengeSignals),
                blocking: false,
                signals: allChallengeSignals.slice(0, 8)
            };
        }
    }

    var result = {
        snapshotId: SNAP_ID,
        url: docUrl,
        title: cleanStr(docTitle, 120),
        scopedSelector: TARGET_SEL,
        coordSpace: '${BrowserSnapshotConfig.COORD_SPACE}',
        viewport: { width: vpW, height: vpH, scrollX: scrollX, scrollY: scrollY },
        pageState: {
            status: pageStatus,
            reason: statusReason,
            visibility: probe.visibility || { visibilityState: 'unknown', hidden: null, hasFocus: 'unknown', readyState: readyState },
            raf: probe.raf || { status: 'unknown', count: null, elapsedMs: null, clockSource: 'unknown' },
            botChallenge: botChallenge
        },
        stats: {
            interactiveCount: interactive.length,
            treeLines: tree.length,
            visibleTextLength: visibleTextLen,
            domVisited: domVisited,
            domBudgetHit: domBudgetHit,
            interactiveTruncated: interactiveTruncated,
            treeTruncated: treeTruncated,
            crossOriginIframes: crossOriginIframes,
            truncated: Boolean(domBudgetHit || interactiveTruncated || treeTruncated)
        },
        interactive: interactive,
        tree: tree
    };

    var serialized = JSON.stringify(result);
    if (serialized.length > MAX_OUTPUT_CHARS) {
        result.stats.truncated = true;
        result.stats.outputBudgetHit = true;
        while (serialized.length > MAX_OUTPUT_CHARS && result.tree.length > 10) {
            result.tree.length = Math.floor(result.tree.length * 0.75);
            result.stats.treeLines = result.tree.length;
            result.stats.treeTruncated = true;
            serialized = JSON.stringify(result);
        }
        while (serialized.length > MAX_OUTPUT_CHARS && result.interactive.length > 10) {
            result.interactive.length = Math.floor(result.interactive.length * 0.75);
            result.stats.interactiveCount = result.interactive.length;
            result.stats.interactiveTruncated = true;
            serialized = JSON.stringify(result);
        }
    }
    return serialized;
})()
""".trimIndent()

        return BrowserUseJS.guardedRead(iife, requiresBody = false)
    }

    /**
     * Click an element identified by a snapshot `ref`.
     * Rejects stale, cross-snapshot, post-navigation, disabled, hidden, or
     * zero-bounds elements explicitly without falling back to physical taps.
     */
    fun clickRef(
        ref: String,
        expectedSnapshotId: String,
        expectedUrl: String? = null,
    ): String {
        val refLit = jsStringLiteral(ref)
        val snapIdLit = jsStringLiteral(expectedSnapshotId)
        val urlLit = expectedUrl?.let { jsStringLiteral(it) } ?: "null"
        val iife = """
(function() {
    var REF = $refLit;
    var EXPECTED_SNAP_ID = $snapIdLit;
    var EXPECTED_URL = $urlLit;
    var REF_STORE_KEY = '__openminis_snapshot_refs_v1__';

    if (typeof Symbol !== 'function' || typeof document === 'undefined' || !document) {
        return JSON.stringify({ error: 'Ref store unavailable in current document' });
    }
    var store = null;
    try { store = document[Symbol.for(REF_STORE_KEY)]; } catch (_) { store = null; }
    if (!store || store.id !== EXPECTED_SNAP_ID) {
        return JSON.stringify({ error: 'Ref ' + REF + ' expired (document reloaded or snapshot superseded). Run snapshot again.' });
    }
    var curUrl = '';
    try { curUrl = String(location.href || ''); } catch (_) {}
    if ((EXPECTED_URL !== null && curUrl !== EXPECTED_URL) || (store.url && curUrl && store.url !== curUrl)) {
        return JSON.stringify({ error: 'Ref ' + REF + ' expired because the page navigated. Run snapshot again.' });
    }

    var entry = store.refs ? store.refs[REF] : null;
    var el = entry ? (typeof entry.deref === 'function' ? entry.deref() : entry) : null;
    if (!el || el.isConnected === false) {
        return JSON.stringify({ error: 'Ref ' + REF + ' is detached from DOM. Run snapshot again.' });
    }

    var dis = false;
    try {
        dis = Boolean(el.disabled) || (el.getAttribute && el.getAttribute('aria-disabled') === 'true');
    } catch (_) {}
    if (dis) {
        return JSON.stringify({ error: 'Element for ref ' + REF + ' is disabled', tag: el.tagName });
    }

    var win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    var rect = null;
    try { rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null; } catch (_) { rect = null; }
    var st = null;
    try { st = win && win.getComputedStyle ? win.getComputedStyle(el) : null; } catch (_) { st = null; }
    var hidden = Boolean(el.hidden) || (el.hasAttribute && el.hasAttribute('hidden')) ||
        (st && (st.display === 'none' || st.visibility === 'hidden' || (st.opacity !== '' && parseFloat(st.opacity) < 0.05))) ||
        !rect || rect.width < 2 || rect.height < 2;
    if (hidden) {
        return JSON.stringify({ error: 'Element for ref ' + REF + ' is hidden or has zero bounds', tag: el.tagName });
    }

    var MouseCtor = (win && win.MouseEvent) || MouseEvent;
    var bOpts = { bubbles: true, cancelable: true, view: win };
    var nbOpts = { bubbles: false, cancelable: true, view: win };
    el.dispatchEvent(new MouseCtor('mouseover', bOpts));
    el.dispatchEvent(new MouseCtor('mouseenter', nbOpts));
    el.dispatchEvent(new MouseCtor('mousemove', bOpts));
    el.dispatchEvent(new MouseCtor('mousedown', bOpts));
    el.dispatchEvent(new MouseCtor('mouseup', bOpts));
    if (typeof el.click === 'function') el.click();
    el.dispatchEvent(new MouseCtor('mouseleave', nbOpts));
    el.dispatchEvent(new MouseCtor('mouseout', bOpts));
    return JSON.stringify({
        clicked: true,
        ref: REF,
        tag: el.tagName,
        text: (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().substring(0, 100)
    });
})()
""".trimIndent()
        return BrowserUseJS.guardedRead(iife, requiresBody = false)
    }

    /**
     * Type text into an editable element identified by a snapshot `ref`.
     * Uses the same input/keyboard/focus event sequence as [BrowserUseJS.type].
     * Never echoes the typed text back in the JSON payload.
     */
    fun typeRef(
        ref: String,
        text: String,
        expectedSnapshotId: String,
        expectedUrl: String? = null,
    ): String {
        val refLit = jsStringLiteral(ref)
        val textLit = jsStringLiteral(text)
        val snapIdLit = jsStringLiteral(expectedSnapshotId)
        val urlLit = expectedUrl?.let { jsStringLiteral(it) } ?: "null"
        val iife = """
(function() {
    var REF = $refLit;
    var TEXT = $textLit;
    var EXPECTED_SNAP_ID = $snapIdLit;
    var EXPECTED_URL = $urlLit;
    var REF_STORE_KEY = '__openminis_snapshot_refs_v1__';

    if (typeof Symbol !== 'function' || typeof document === 'undefined' || !document) {
        return JSON.stringify({ error: 'Ref store unavailable in current document' });
    }
    var store = null;
    try { store = document[Symbol.for(REF_STORE_KEY)]; } catch (_) { store = null; }
    if (!store || store.id !== EXPECTED_SNAP_ID) {
        return JSON.stringify({ error: 'Ref ' + REF + ' expired (document reloaded or snapshot superseded). Run snapshot again.' });
    }
    var curUrl = '';
    try { curUrl = String(location.href || ''); } catch (_) {}
    if ((EXPECTED_URL !== null && curUrl !== EXPECTED_URL) || (store.url && curUrl && store.url !== curUrl)) {
        return JSON.stringify({ error: 'Ref ' + REF + ' expired because the page navigated. Run snapshot again.' });
    }

    var entry = store.refs ? store.refs[REF] : null;
    var el = entry ? (typeof entry.deref === 'function' ? entry.deref() : entry) : null;
    if (!el || el.isConnected === false) {
        return JSON.stringify({ error: 'Ref ' + REF + ' is detached from DOM. Run snapshot again.' });
    }

    var dis = false;
    try {
        dis = Boolean(el.disabled) || (el.getAttribute && el.getAttribute('aria-disabled') === 'true');
    } catch (_) {}
    if (dis) {
        return JSON.stringify({ error: 'Element for ref ' + REF + ' is disabled', tag: el.tagName });
    }

    var ro = false;
    try {
        ro = Boolean(el.readOnly) || (el.getAttribute && el.getAttribute('aria-readonly') === 'true');
    } catch (_) {}
    if (ro) {
        return JSON.stringify({ error: 'Element for ref ' + REF + ' is read-only', tag: el.tagName });
    }

    var win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    var rect = null;
    try { rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null; } catch (_) { rect = null; }
    var st = null;
    try { st = win && win.getComputedStyle ? win.getComputedStyle(el) : null; } catch (_) { st = null; }
    var hidden = Boolean(el.hidden) || (el.hasAttribute && el.hasAttribute('hidden')) ||
        (st && (st.display === 'none' || st.visibility === 'hidden' || (st.opacity !== '' && parseFloat(st.opacity) < 0.05))) ||
        !rect || rect.width < 2 || rect.height < 2;
    if (hidden) {
        return JSON.stringify({ error: 'Element for ref ' + REF + ' is hidden or has zero bounds', tag: el.tagName });
    }

    var tag = el.tagName ? String(el.tagName).toUpperCase() : '';
    // date/time/number may carry keyboard constraints; type_ref describes a
    // text draft and should not pretend an arbitrary value is valid.
    var nonTextInput = { button: 1, submit: 1, reset: 1, checkbox: 1, radio: 1, file: 1, image: 1, range: 1, color: 1, hidden: 1, date: 1, 'datetime-local': 1, month: 1, week: 1, time: 1, number: 1 };
    var inputType = tag === 'INPUT' ? String(el.type || 'text').toLowerCase() : '';
    // type_ref is text-entry only: do not silently uncheck/reset a checkbox or
    // button by assigning its value. Those require their normal click action.
    var isEditable = (tag === 'TEXTAREA' && !el.disabled) ||
        (tag === 'INPUT' && !nonTextInput[inputType] && !el.disabled) ||
        Boolean(el.isContentEditable && !el.disabled) ||
        (el.getAttribute && !el.disabled && (el.getAttribute('contenteditable') === 'true' || el.getAttribute('contenteditable') === ''));
    if (!isEditable) {
        return JSON.stringify({ error: 'Element for ref ' + REF + ' is not a text input', tag: el.tagName });
    }

    if (typeof el.focus === 'function') el.focus();
    if (tag === 'INPUT' || tag === 'TEXTAREA') {
        var proto = (tag === 'TEXTAREA')
            ? (typeof HTMLTextAreaElement !== 'undefined' ? HTMLTextAreaElement.prototype : null)
            : (typeof HTMLInputElement !== 'undefined' ? HTMLInputElement.prototype : null);
        var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
        if (desc && desc.set) {
            desc.set.call(el, TEXT);
        } else {
            el.value = TEXT;
        }
    } else {
        el.innerText = TEXT;
    }

    var KeyCtor = (win && win.KeyboardEvent) || KeyboardEvent;
    var InpCtor = (win && win.InputEvent) || (typeof InputEvent !== 'undefined' ? InputEvent : Event);
    var EvCtor = (win && win.Event) || Event;
    var FocCtor = (win && win.FocusEvent) || (typeof FocusEvent !== 'undefined' ? FocusEvent : EvCtor);

    for (var i = 0; i < TEXT.length; i++) {
        var c = TEXT[i];
        el.dispatchEvent(new KeyCtor('keydown', { key: c, bubbles: true }));
        el.dispatchEvent(new KeyCtor('keypress', { key: c, bubbles: true }));
        el.dispatchEvent(new InpCtor('input', { data: c, inputType: 'insertText', bubbles: true }));
        el.dispatchEvent(new KeyCtor('keyup', { key: c, bubbles: true }));
    }
    if (!el.disabled) el.dispatchEvent(new EvCtor('change', { bubbles: true }));
    try {
        if (window.angular) {
            var ngEl = window.angular.element(el);
            var scope = ngEl.scope() || (ngEl.injector && ngEl.injector().get('${'$'}rootScope'));
            if (scope && !scope.${'$'}${'$'}phase) scope.${'$'}apply();
        }
    } catch (_) {}
    try {
        if (el.__vue__) el.__vue__.${'$'}forceUpdate();
        if (el._vei || el.__vueParentComponent) el.dispatchEvent(new EvCtor('input', { bubbles: true }));
    } catch (_) {}
    if (tag === 'INPUT' || tag === 'TEXTAREA' || el.isContentEditable) {
        el.dispatchEvent(new FocCtor('blur', { bubbles: true, relatedTarget: null }));
        el.dispatchEvent(new FocCtor('focusout', { bubbles: true, relatedTarget: null }));
    }
    return JSON.stringify({ typed: true, ref: REF, tag: el.tagName, length: TEXT.length });
})()
""".trimIndent()
        return BrowserUseJS.guardedRead(iife, requiresBody = false)
    }
}

/**
 * Formats the JSON snapshot returned by [BrowserSnapshotJS.snapshot] into a
 * bounded, protocol-compatible text representation for `BrowserActionResult`.
 */
object BrowserSnapshotFormatter {

    fun format(json: JSONObject): String {
        val sb = StringBuilder()
        val snapId = json.optString("snapshotId", "?")
        val url = json.optString("url", "")
        val title = json.optString("title", "")
        val scoped = json.optString("scopedSelector", "")
        val coordSpace = json.optString("coordSpace", BrowserSnapshotConfig.COORD_SPACE)
        val vp = json.optJSONObject("viewport")
        val vpW = vp?.optInt("width", 0) ?: 0
        val vpH = vp?.optInt("height", 0) ?: 0

        sb.appendLine("Snapshot $snapId")
        if (url.isNotEmpty()) sb.appendLine("  URL: $url")
        if (title.isNotEmpty()) sb.appendLine("  Title: $title")
        if (scoped.isNotEmpty()) sb.appendLine("  Selector: $scoped")
        if (vpW > 0 || vpH > 0) sb.appendLine("  Viewport: ${vpW}x${vpH}")
        val scrollX = vp?.let { if (it.has("scrollX")) it.optInt("scrollX", 0) else null }
        val scrollY = vp?.let { if (it.has("scrollY")) it.optInt("scrollY", 0) else null }
        if (scrollX != null && scrollY != null) sb.appendLine("  Scroll: x=$scrollX y=$scrollY (document offset of this sampling pass)")
        sb.appendLine("  Coord space: $coordSpace (viewport-relative CSS px; not physical screen coords)")

        val pageState = json.optJSONObject("pageState")
        if (pageState != null) {
            val status = pageState.optString("status", "unknown")
            val reason = pageState.optString("reason", "unknown")
            val vis = pageState.optJSONObject("visibility")
            val visState = vis?.optString("visibilityState", "unknown") ?: "unknown"
            val hasFocus = if (vis != null && vis.has("hasFocus")) vis.opt("hasFocus").toString() else "unknown"
            val readyState = vis?.optString("readyState", "unknown") ?: "unknown"
            val raf = pageState.optJSONObject("raf")
            val rafStatus = raf?.optString("status", "unknown") ?: "unknown"
            val rafCount = if (raf != null && !raf.isNull("count")) raf.opt("count").toString() else "unknown"
            val rafElapsed = if (raf != null && !raf.isNull("elapsedMs")) "${raf.opt("elapsedMs")}ms" else "unknown"
            val clockSrc = raf?.optString("clockSource", "unknown") ?: "unknown"
            sb.appendLine(
                "  Page state: $status ($reason) | visibility=$visState | focus=$hasFocus | " +
                    "ready=$readyState | raf=$rafStatus (count=$rafCount, elapsed=$rafElapsed, clock=$clockSrc)",
            )

            val bc = pageState.optJSONObject("botChallenge")
            if (bc != null) {
                val bcStatus = bc.optString("status", "unknown")
                val bcConf = bc.optString("confidence", "unknown")
                val bcVendor = if (bc.isNull("vendor")) "none" else bc.optString("vendor", "none")
                val bcBlocking = bc.optBoolean("blocking", false)
                val sigArr = bc.optJSONArray("signals")
                val sigs = buildList {
                    if (sigArr != null) {
                        for (i in 0 until sigArr.length()) {
                            sigArr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
                        }
                    }
                }
                sb.appendLine(
                    "  Bot challenge: status=$bcStatus confidence=$bcConf vendor=$bcVendor " +
                        "blocking=$bcBlocking" +
                        if (sigs.isNotEmpty()) " signals=${sigs.joinToString(",")}" else "",
                )
            }
        }

        val stats = json.optJSONObject("stats")
        val interactive = json.optJSONArray("interactive") ?: JSONArray()
        val tree = json.optJSONArray("tree") ?: JSONArray()
        if (stats != null) {
            val truncated = stats.optBoolean("truncated", false)
            val domBudgetHit = stats.optBoolean("domBudgetHit", false)
            val xFrames = stats.optInt("crossOriginIframes", 0)
            sb.appendLine(
                "  Stats: interactive=${interactive.length()} treeLines=${tree.length()} " +
                    "domVisited=${stats.optInt("domVisited", 0)} truncated=$truncated" +
                    (if (domBudgetHit) " domBudgetHit=true" else "") +
                    (if (xFrames > 0) " crossOriginIframes=$xFrames" else ""),
            )
        }

        sb.appendLine("Interactive elements (${interactive.length()}):")
        if (interactive.length() == 0) {
            sb.appendLine("  (none)")
        } else {
            for (i in 0 until interactive.length()) {
                val el = interactive.optJSONObject(i) ?: continue
                val ref = el.optString("ref", "?")
                val tag = el.optString("tag", "?")
                val role = el.optString("role", tag)
                val name = el.optString("name", "")
                val rect = el.optJSONObject("rect")
                val rectStr = if (rect != null) {
                    "${rect.optInt("x")},${rect.optInt("y")} ${rect.optInt("w")}x${rect.optInt("h")}"
                } else "?"
                val line = buildString {
                    append("  [$ref] <$tag> role=$role")
                    if (name.isNotEmpty()) append(" \"$name\"")
                    append(" rect=($rectStr)")
                    if (el.has("inViewport")) append(" in_vp=${el.optBoolean("inViewport")}")
                    if (el.optBoolean("disabled", false)) append(" disabled")
                    val inputType = el.optString("inputType", "")
                    if (inputType.isNotEmpty()) append(" type=$inputType")
                    if (el.has("checked")) append(" checked=${el.optBoolean("checked")}")
                    val value = el.optString("value", "")
                    if (value.isNotEmpty()) append(" value=\"$value\"")
                    val href = el.optString("href", "")
                    if (href.isNotEmpty()) append(" href=$href")
                }
                if (sb.length + line.length + 1 > BrowserSnapshotConfig.MAX_OUTPUT_CHARS - 128) {
                    sb.appendLine("  ... (output budget reached)")
                    break
                }
                sb.appendLine(line)
            }
        }

        sb.appendLine("Semantic tree (${tree.length()} lines, bounded semantic overview):")
        if (tree.length() == 0) {
            sb.appendLine("  (empty)")
        } else {
            for (i in 0 until tree.length()) {
                val line = "  " + tree.optString(i, "")
                if (sb.length + line.length + 1 > BrowserSnapshotConfig.MAX_OUTPUT_CHARS - 64) {
                    sb.appendLine("  ... (output budget reached)")
                    break
                }
                sb.appendLine(line)
            }
        }

        return sb.toString().trimEnd().take(BrowserSnapshotConfig.MAX_OUTPUT_CHARS)
    }
}
