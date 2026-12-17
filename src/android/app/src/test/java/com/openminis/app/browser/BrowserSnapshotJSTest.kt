package com.openminis.app.browser

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Node-backed minimal fake DOM tests for the shipped JavaScript in
 * [BrowserSnapshotJS] and regression checks for key actions in [BrowserUseJS].
 * Runs outside Android (in Node `vm`) with a deterministic DOM mock.
 */
class BrowserSnapshotJSTest {

    companion object {
        private var node: String? = null

        @BeforeClass @JvmStatic
        fun findNode() {
            val home = System.getProperty("user.home")
            val nvm = File(home, ".nvm/versions/node").listFiles()?.map { File(it, "bin/node").path } ?: emptyList()
            node = (listOfNotNull(System.getenv("NODE"), "node", "/opt/homebrew/bin/node", "/usr/local/bin/node") + nvm)
                .firstOrNull { runCatching { ProcessBuilder(it, "-e", "0").start().waitFor(10, TimeUnit.SECONDS) }.getOrDefault(false) }
        }

        private const val HARNESS_PRELUDE = """
function createFakeBrowser(opts) {
  opts = opts || {};
  var url = opts.url || 'https://example.com/app';
  var title = opts.title || 'Example App';
  var readyState = opts.readyState || 'complete';
  var contentType = opts.contentType || 'text/html';
  var visState = opts.visibilityState || 'visible';
  var hiddenFlag = typeof opts.hidden === 'boolean' ? opts.hidden : false;
  var focused = typeof opts.hasFocus === 'boolean' ? opts.hasFocus : true;

  function EventObj(type, init) {
    this.type = type;
    init = init || {};
    for (var k in init) this[k] = init[k];
  }

  function makeEl(spec, ownerDoc) {
    var el = {
      nodeType: 1,
      tagName: (spec.tagName || 'DIV').toUpperCase(),
      id: spec.id || '',
      className: spec.className || '',
      type: spec.type || '',
      value: spec.value !== undefined ? spec.value : '',
      placeholder: spec.placeholder || '',
      href: spec.href || '',
      src: spec.src || '',
      disabled: Boolean(spec.disabled),
      readOnly: Boolean(spec.readOnly),
      checked: Boolean(spec.checked),
      hidden: Boolean(spec.hidden),
      isConnected: spec.isConnected !== undefined ? spec.isConnected : true,
      isContentEditable: Boolean(spec.isContentEditable),
      // Link names in HTML include text nodes. The fixture uses textNode as
      // the label shorthand; fall back to it when no innerText was provided.
      innerText: spec.innerText !== undefined ? spec.innerText : (spec.textNode || ''),
      textContent: spec.textContent !== undefined ? spec.textContent : (spec.innerText || spec.textNode || ''),
      children: [],
      childNodes: [],
      attrs: Object.assign({}, spec.attrs || {}),
      style: Object.assign({ display: 'block', visibility: 'visible', opacity: '1', overflowY: 'visible' }, spec.style || {}),
      rect: Object.assign({ x: 10, y: 20, left: 10, top: 20, width: 100, height: 32, right: 110, bottom: 52 }, spec.rect || {}),
      events: [],
      clickedCount: 0,
      focusedCount: 0,
      ownerDocument: ownerDoc,
      parentElement: null,
      getAttribute: function(n) {
        if (n === 'id' && this.id) return this.id;
        if (n === 'class' && this.className) return this.className;
        if (n === 'href' && this.href) return this.href;
        if (n === 'src' && this.src) return this.src;
        if (n === 'type' && this.type) return this.type;
        if (n === 'placeholder' && this.placeholder) return this.placeholder;
        return Object.prototype.hasOwnProperty.call(this.attrs, n) ? this.attrs[n] : null;
      },
      hasAttribute: function(n) { return this.getAttribute(n) !== null; },
      getBoundingClientRect: function() {
        if (spec.throwOnRect) throw new Error('rect boom');
        return this.rect;
      },
      dispatchEvent: function(ev) { this.events.push(ev.type); return true; },
      click: function() { this.clickedCount++; },
      focus: function() { this.focusedCount++; },
      contains: function(other) {
        if (other === this) return true;
        for (var i = 0; i < this.children.length; i++) {
          if (this.children[i].contains && this.children[i].contains(other)) return true;
        }
        return false;
      }
    };
    if (spec.throwOnInnerText) {
      Object.defineProperty(el, 'innerText', { get: function() { throw new Error('innerText boom'); } });
    }
    if (spec.throwOnShadowRoot) {
      Object.defineProperty(el, 'shadowRoot', { get: function() { throw new Error('shadow boom'); } });
    } else if (spec.shadowChildren) {
      var sr = { children: [] };
      spec.shadowChildren.forEach(function(sc) { sr.children.push(makeEl(sc, ownerDoc)); });
      el.shadowRoot = sr;
    }
    if (spec.crossOriginIframe) {
      Object.defineProperty(el, 'contentDocument', {
        get: function() { throw new Error('SecurityError: Blocked a frame with origin'); }
      });
    } else if (spec.sameOriginDoc) {
      var subDoc = createFakeBrowser(spec.sameOriginDoc).document;
      el.contentDocument = subDoc;
    }
    if (spec.textNode) {
      el.childNodes.push({ nodeType: 3, textContent: spec.textNode });
    }
    (spec.children || []).forEach(function(cs) {
      var c = makeEl(cs, ownerDoc);
      c.parentElement = el;
      el.children.push(c);
      el.childNodes.push(c);
    });
    return el;
  }

  var allBySelector = Object.create(null);
  var document = {
    readyState: readyState,
    title: title,
    contentType: contentType,
    visibilityState: visState,
    hidden: hiddenFlag,
    hasFocus: opts.omitHasFocus ? undefined : function() { return focused; },
    forms: [],
    links: [],
    images: [],
    scripts: opts.scripts || [],
    documentElement: { scrollHeight: 900, scrollWidth: 412, scrollTop: 0, innerText: opts.docElText || '', textContent: opts.docElText || '' },
    body: null,
    defaultView: null,
    getElementById: function(id) { return allBySelector['#' + id] || null; },
    querySelector: function(sel) {
      if (sel.indexOf('[unclosed') >= 0) throw new SyntaxError('Failed to execute querySelector');
      return allBySelector[sel] || null;
    },
    querySelectorAll: function(sel) {
      if (sel === 'iframe') return allBySelector.__iframes || [];
      return allBySelector['ALL:' + sel] || [];
    }
  };
  if (opts.omitHasFocus) delete document.hasFocus;

  if (!opts.noBody) {
    document.body = makeEl({
      tagName: 'BODY',
      innerText: opts.bodyText !== undefined ? opts.bodyText : '',
      textContent: opts.bodyText !== undefined ? opts.bodyText : '',
      children: opts.children || []
    }, document);
  }

  function indexTree(node) {
    if (!node) return;
    if (node.id) allBySelector['#' + node.id] = node;
    if (node.tagName === 'IFRAME') {
      allBySelector.__iframes = allBySelector.__iframes || [];
      allBySelector.__iframes.push(node);
    }
    if (node.className) {
      node.className.split(/\s+/).forEach(function(c) {
        if (c) {
          if (!allBySelector['.' + c]) allBySelector['.' + c] = node;
          allBySelector['ALL:.' + c] = allBySelector['ALL:.' + c] || [];
          allBySelector['ALL:.' + c].push(node);
        }
      });
    }
    (node.children || []).forEach(indexTree);
    if (node.shadowRoot && node.shadowRoot.children) node.shadowRoot.children.forEach(indexTree);
  }
  indexTree(document.body);
  if (opts.selectorOverrides) {
    Object.keys(opts.selectorOverrides).forEach(function(k) {
      allBySelector[k] = opts.selectorOverrides[k];
    });
  }

  var window = {
    innerWidth: opts.vw !== undefined ? opts.vw : 412,
    innerHeight: opts.vh !== undefined ? opts.vh : 915,
    scrollX: 0,
    scrollY: 0,
    scrollBy: function(dx, dy) { window.scrollX += dx; window.scrollY += dy; },
    location: { href: url },
    navigator: { userAgent: 'NativeMinisUA/1.0' },
    getComputedStyle: function(el) {
      if (el && el.throwOnStyle) throw new Error('style boom');
      return el ? el.style : null;
    },
    MouseEvent: EventObj,
    KeyboardEvent: EventObj,
    InputEvent: EventObj,
    FocusEvent: EventObj,
    Event: EventObj
  };
  document.defaultView = window;

  return {
    window: window,
    document: document,
    location: window.location,
    navigator: window.navigator,
    MouseEvent: EventObj,
    KeyboardEvent: EventObj,
    InputEvent: EventObj,
    FocusEvent: EventObj,
    Event: EventObj,
    HTMLInputElement: { prototype: {} },
    HTMLTextAreaElement: { prototype: {} },
    URL: URL,
    performance: opts.noClock ? undefined : { now: function() { return 1000; } },
    Date: opts.noClock ? undefined : Date,
    console: { log: function() {} }
  };
}
"""
    }

    private fun runInNode(scriptBody: String): String {
        val bin = node
        assumeTrue("node is not installed", bin != null)
        val tmp = File.createTempFile("snap_js_test", ".js")
        return try {
            tmp.writeText(HARNESS_PRELUDE + "\n" + scriptBody)
            val proc = ProcessBuilder(bin, tmp.path).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            assertEquals("node failed ($code): $out", 0, code)
            out.trim()
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `snapshot isolates namespace, redacts passwords, sanitizes hrefs, and handles shadow and cross-origin iframe`() {
        val snapScript = BrowserSnapshotJS.snapshot("s1")
        val clickRefScript = BrowserSnapshotJS.clickRef("s1-e4", "s1", "https://example.com/app")
        val typeRefScript = BrowserSnapshotJS.typeRef("s1-e2", "alice", "s1", "https://example.com/app")

        val out = runInNode(
            """
            const vm = require('vm');
            const env = createFakeBrowser({
              url: 'https://example.com/app',
              bodyText: 'Welcome to Example App. ' + 'Content '.repeat(35),
              children: [
                { tagName: 'NAV', children: [
                  { tagName: 'A', href: 'https://user:secret@example.com/docs/' + 'x'.repeat(200), textNode: 'Docs' },
                  { tagName: 'A', href: 'javascript:alert(1)', textNode: 'BadLink' }
                ]},
                { tagName: 'FORM', children: [
                  { tagName: 'INPUT', type: 'text', placeholder: 'Username', value: '' },
                  { tagName: 'INPUT', type: 'password', placeholder: 'Password', value: 'hunter2secret' },
                  { tagName: 'INPUT', type: 'hidden', value: 'csrf' },
                  { tagName: 'BUTTON', innerText: 'DisabledBtn', disabled: true },
                  { tagName: 'DIV', attrs: { role: 'button' }, textNode: 'ShadowHost', shadowChildren: [
                    { tagName: 'BUTTON', innerText: 'InsideShadow' }
                  ]}
                ]},
                { tagName: 'IFRAME', src: 'https://thirdparty.example/frame', crossOriginIframe: true },
                { tagName: 'DIV', throwOnRect: true, throwOnInnerText: true, textNode: 'BrokenNode' }
              ]
            });
            const ctx = vm.createContext(env);
            const beforeKeys = Object.keys(env);
            const raw = vm.runInContext(${JSONObject.quote(snapScript)}, ctx);
            const afterKeys = Object.keys(env);
            const parsed = JSON.parse(raw);

            // Click shadow button (s1-e4 or find by name)
            const shadowItem = parsed.interactive.find(x => x.name === 'InsideShadow');
            const textItem = parsed.interactive.find(x => x.role === 'textbox' && x.inputType === 'text');
            const typeOut = JSON.parse(vm.runInContext(${JSONObject.quote(typeRefScript)}.replace('"s1-e2"', JSON.stringify(textItem.ref)), ctx));
            const clickOut = JSON.parse(vm.runInContext(${JSONObject.quote(clickRefScript)}.replace('"s1-e4"', JSON.stringify(shadowItem.ref)), ctx));

            process.stdout.write(JSON.stringify({
              keysAdded: afterKeys.filter(k => beforeKeys.indexOf(k) < 0),
              docKeys: Object.keys(env.document).filter(k => k.indexOf('snap') >= 0),
              rawContainsSecret: raw.indexOf('hunter2secret') >= 0 || raw.indexOf('user:secret') >= 0,
              parsed: parsed,
              typeOut: typeOut,
              clickOut: clickOut,
              uaUnchanged: env.navigator.userAgent === 'NativeMinisUA/1.0'
            }));
            """.trimIndent(),
        )
        val res = JSONObject(out)
        assertEquals(0, res.getJSONArray("keysAdded").length())
        assertEquals(0, res.getJSONArray("docKeys").length())
        assertFalse("password or credentials leaked", res.getBoolean("rawContainsSecret"))
        assertTrue(res.getBoolean("uaUnchanged"))

        val snap = res.getJSONObject("parsed")
        assertEquals("viewport_css_px", snap.getString("coordSpace"))
        assertEquals("content", snap.getJSONObject("pageState").getString("status"))
        assertEquals(1, snap.getJSONObject("stats").getInt("crossOriginIframes"))
        // The fake link's label is its text node; browsers expose that as the
        // accessible name. Assert it explicitly to catch DOM-shape mismatches
        // in this harness, not just fail later in an unrelated find().
        val items = snap.getJSONArray("interactive")
        val labels = (0 until items.length()).map { items.getJSONObject(it).optString("name") }
        assertTrue("expected real link label in $labels", labels.any { it.contains("Docs") })
        assertTrue("expected shadow button label in $labels", labels.any { it.contains("InsideShadow") })
        val byName = (0 until items.length()).map { items.getJSONObject(it) }
        val pw = byName.first { it.optString("inputType") == "password" }
        assertEquals("[redacted]", pw.getString("value"))
        assertTrue(byName.none { it.optString("inputType") == "hidden" })

        val badLink = byName.first { it.getString("name") == "BadLink" }
        assertEquals("[javascript:]", badLink.getString("href"))

        val docsLink = byName.first { it.getString("name") == "Docs" }
        assertFalse(docsLink.getString("href").contains("secret"))
        assertTrue(docsLink.getString("href").length <= BrowserSnapshotConfig.MAX_HREF_LEN)

        assertTrue(res.getJSONObject("typeOut").getBoolean("typed"))
        assertTrue(res.getJSONObject("clickOut").getBoolean("clicked"))
    }

    @Test
    fun `pageState distinguishes content with keywords, interstitial challenge, blank, error, and unknown clock`() {
        val snapKeywordArticle = BrowserSnapshotJS.snapshot("s1")
        val snapChallenge = BrowserSnapshotJS.snapshot("s2")
        val snapBlank = BrowserSnapshotJS.snapshot("s3")
        val snapErr = BrowserSnapshotJS.snapshot("s4")
        // Deliberately do not set performance/clock in env3: the probe must
        // still settle honestly (unknown rAF) within the host's deadline.
        val snapProbe = BrowserSnapshotJS.probeScript(50)

        val out = runInNode(
            """
            const vm = require('vm');
            const probeTimer = setTimeout, probeClear = clearTimeout;
            // 1. Article mentioning Cloudflare Turnstile & Access Denied should NOT be blocked
            const ctx1 = vm.createContext(createFakeBrowser({
              title: 'How Turnstile and WAF work',
              bodyText: 'This technical blog explains Cloudflare Turnstile, Access Denied responses, and perimeterx headers in detail. '.repeat(5),
              children: [{ tagName: 'MAIN', textNode: 'Article body' }]
            }));
            const r1 = JSON.parse(vm.runInContext(${JSONObject.quote(snapKeywordArticle)}, ctx1));

            // 2. Real interstitial challenge (low content + DOM + title)
            const env2 = createFakeBrowser({
              title: 'Just a moment...',
              bodyText: 'Checking your browser before accessing the site.',
              scripts: [{ src: 'https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/orchestrate.js' }],
              children: [{ tagName: 'DIV', id: 'challenge-form', textNode: 'Verifying you are human' }]
            });
            const r2 = JSON.parse(vm.runInContext(${JSONObject.quote(snapChallenge)}, vm.createContext(env2)));

            // 4. Error page (404); work starts after the probe settles.
            const env4 = createFakeBrowser({ title: '404 Not Found', bodyText: '404 Not Found' });
            const r4 = JSON.parse(vm.runInContext(${JSONObject.quote(snapErr)}, vm.createContext(env4)));

            (async () => {
              // 3. Loading / empty unconfirmed page with missing clock/rAF.
              // A browser provides timer APIs; supply them explicitly to the
              // VM because vm contexts have no default setTimeout. Keep the
              // optional performance clock absent and await the real probe
              // result; the production host resolves the bridge response.
              const env3 = createFakeBrowser({ noBody: true, readyState: 'loading', noClock: true, omitHasFocus: true });
              const ctx3 = vm.createContext({ ...env3, setTimeout: probeTimer, clearTimeout: probeClear });
              const r3 = JSON.parse(vm.runInContext(${JSONObject.quote(snapBlank)}, ctx3));
              const probe3raw = vm.runInContext(${JSONObject.quote(snapProbe)}, ctx3);
              const probe3 = (typeof probe3raw === 'string') ? JSON.parse(probe3raw) : JSON.parse(await probe3raw);
              process.stdout.write(JSON.stringify({ r1, r2, r3, r4, probe3 }));
            })();
            """.trimIndent(),
        )
        val res = JSONObject(out)
        val r1 = res.getJSONObject("r1").getJSONObject("pageState")
        assertEquals("content", r1.getString("status"))
        assertEquals("none", r1.getJSONObject("botChallenge").getString("status"))
        assertFalse(r1.getJSONObject("botChallenge").getBoolean("blocking"))

        val r2 = res.getJSONObject("r2").getJSONObject("pageState")
        assertEquals("suspected_challenge", r2.getString("status"))
        assertEquals("suspected", r2.getJSONObject("botChallenge").getString("status"))
        assertEquals("high", r2.getJSONObject("botChallenge").getString("confidence"))
        assertTrue(r2.getJSONObject("botChallenge").getBoolean("blocking"))

        val r3 = res.getJSONObject("r3").getJSONObject("pageState")
        assertEquals("blank_unconfirmed", r3.getString("status"))
        assertEquals("unknown", r3.getJSONObject("visibility").get("hasFocus"))
        assertEquals("unknown", r3.getJSONObject("raf").getString("status"))
        assertEquals("unknown", res.getJSONObject("probe3").getJSONObject("raf").getString("clockSource"))

        val r4 = res.getJSONObject("r4").getJSONObject("pageState")
        assertEquals("error_page", r4.getString("status"))
        assertEquals("none", r4.getJSONObject("botChallenge").getString("status"))
    }

    @Test
    fun `selector scoping blocks injection and clickRef rejects disabled and navigated refs`() {
        val snapScoped = BrowserSnapshotJS.snapshot("s1", selector = "#panel")
        val snapInjected = BrowserSnapshotJS.snapshot("s1", selector = "x'); globalThis.__pwned=1; //")
        val clickDisabled = BrowserSnapshotJS.clickRef("s1-e1", "s1", "https://example.com/app")
        val clickNavigated = BrowserSnapshotJS.clickRef("s1-e2", "s1", "https://example.com/app")

        val out = runInNode(
            """
            const vm = require('vm');
            const env = createFakeBrowser({
              url: 'https://example.com/app',
              children: [
                { tagName: 'BUTTON', id: 'outside', innerText: 'Outside' },
                { tagName: 'DIV', id: 'panel', children: [
                  { tagName: 'BUTTON', innerText: 'Disabled', disabled: true },
                  { tagName: 'BUTTON', innerText: 'Go' }
                ]}
              ]
            });
            const ctx = vm.createContext(env);
            const scoped = JSON.parse(vm.runInContext(${JSONObject.quote(snapScoped)}, ctx));
            const inj = JSON.parse(vm.runInContext(${JSONObject.quote(snapInjected)}, ctx));
            const disRes = JSON.parse(vm.runInContext(${JSONObject.quote(clickDisabled)}, ctx));
            env.window.location.href = 'https://example.com/other';
            const navRes = JSON.parse(vm.runInContext(${JSONObject.quote(clickNavigated)}, ctx));
            process.stdout.write(JSON.stringify({ scoped, inj, pwned: Boolean(env.__pwned), disRes, navRes }));
            """.trimIndent(),
        )
        val res = JSONObject(out)
        val scoped = res.getJSONObject("scoped")
        assertEquals(2, scoped.getJSONArray("interactive").length())
        assertFalse(res.getBoolean("pwned"))
        assertTrue(res.getJSONObject("inj").has("error"))
        assertTrue(res.getJSONObject("disRes").getString("error").contains("disabled"))
        assertTrue(res.getJSONObject("navRes").getString("error").contains("navigated"))
    }

    @Test
    fun `regression checks for existing BrowserUseJS actions`() {
        val getTextJs = BrowserUseJS.getText(null)
        val getInfoJs = BrowserUseJS.getPageInfo()
        val clickJs = BrowserUseJS.click("#go")
        val typeJs = BrowserUseJS.type("#q", "hello")
        val backboneJs = BrowserUseJS.getBackbone(4)

        val out = runInNode(
            """
            const vm = require('vm');
            const env = createFakeBrowser({
              bodyText: 'Hello regression',
              children: [
                { tagName: 'BUTTON', id: 'go', innerText: 'Go' },
                { tagName: 'INPUT', id: 'q', type: 'text' },
                { tagName: 'INPUT', id: 'pw', type: 'password', value: 'secret123' }
              ]
            });
            const ctx = vm.createContext(env);
            const t = JSON.parse(vm.runInContext(${JSONObject.quote(getTextJs)}, ctx));
            const info = JSON.parse(vm.runInContext(${JSONObject.quote(getInfoJs)}, ctx));
            const c = JSON.parse(vm.runInContext(${JSONObject.quote(clickJs)}, ctx));
            const ty = JSON.parse(vm.runInContext(${JSONObject.quote(typeJs)}, ctx));
            const bb = vm.runInContext(${JSONObject.quote(backboneJs)}, ctx);
            process.stdout.write(JSON.stringify({ t, info, c, ty, bbHasSecret: bb.indexOf('secret123') >= 0 }));
            """.trimIndent(),
        )
        val res = JSONObject(out)
        assertEquals("Hello regression", res.getJSONObject("t").getString("text"))
        assertEquals(412, res.getJSONObject("info").getInt("viewportWidth"))
        assertTrue(res.getJSONObject("c").getBoolean("clicked"))
        assertTrue(res.getJSONObject("ty").getBoolean("typed"))
        assertFalse(res.getBoolean("bbHasSecret"))
    }
}
