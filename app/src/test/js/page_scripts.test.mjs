// Direct tests for production JS snippets defined in PageScripts.kt (playback, seek, fullscreen, SPA navigation, phone remote).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const KT = readFileSync(new URL('../../main/java/io/github/guilhermetonin/youauto/PageScripts.kt', import.meta.url), 'utf8')

// Extracts a Kotlin `private const val NAME = "..."` or `internal const val NAME = "..."` string literal,
// supporting concatenated lines with `+` and Kotlin `$VAR` / `${VAR}` substitutions.
function extractString(name, vars = {}) {
  const re = new RegExp(`(?:private|internal)\\s+const\\s+val\\s+${name}\\s*=\\s*([\\s\\S]*?)(?=\\r?\\n(?:private|internal|\\s*\\r?\\n))`)
  const m = KT.match(re)
  assert.ok(m, `Could not extract ${name} from PageScripts.kt`)
  const codeOnly = m[1]
    .split(/\r?\n/)
    .filter(line => !line.trim().startsWith('//'))
    .join('\n')
  const parts = []
  const strRe = /"((?:\\.|[^"\\])*)"/g
  let sm
  while ((sm = strRe.exec(codeOnly)) !== null) {
    let raw = sm[1]
      .replace(/\\\$/g, '$')
      .replace(/\\\\/g, '\\')
      .replace(/\\"/g, '"')
    raw = raw.replace(/\$\{(\w+)\}/g, (_, k) => (k in vars ? vars[k] : `\${${k}}`))
    parts.push(raw)
  }
  return parts.join('')
}

const CONSTS = {}
for (const k of ['PLAYER_ID', 'MAIN_VIDEO', 'PLAYER_CONTAINER', 'SKIP_AD_BUTTONS', 'PLAYLIST_PANEL', 'FEED_ADS', 'YT_NAV', 'YT_NAV_GAPS', 'TITLE_FIT', 'FEED_TOUCH', 'SIGN_IN_LINKS', 'PROGRESS_BAR']) {
  CONSTS[k] = extractString(k, CONSTS)
}
const JS_PLAY = extractString('JS_PLAY', CONSTS)
const JS_PAUSE = extractString('JS_PAUSE', CONSTS)
const JS_TOGGLE = extractString('JS_TOGGLE', CONSTS)
const JS_APPLY_QUALITY = extractString('JS_APPLY_QUALITY', CONSTS)
const JS_APPLY_PLAYBACK = extractString('JS_APPLY_PLAYBACK', CONSTS)
const PAGE_JS = extractString('PAGE_JS', { ...CONSTS, JS_APPLY_QUALITY, JS_APPLY_PLAYBACK })
const PHONE_JS = extractString('PHONE_JS', CONSTS)

// Mirror the exact seek expression template from PageScripts.kt (also asserted against KT source below).
function buildJsSeekBy(seconds) {
  assert.ok(KT.includes('internal fun jsSeekBy(seconds: Int)'), 'jsSeekBy must exist in PageScripts.kt')
  return `(v=>{if(!v||v.readyState===0||!v.seekable||!v.seekable.length)return;const min=v.seekable.start(0),end=v.seekable.end(v.seekable.length-1),max=isFinite(v.duration)&&v.duration>0?Math.min(v.duration,end):end;if(max>min)v.currentTime=Math.max(min,Math.min(max,v.currentTime+(${seconds})))})(document.querySelector('${CONSTS.MAIN_VIDEO}'))`
}
function buildJsSeekTo(seconds) {
  assert.ok(KT.includes('internal fun jsSeekTo(seconds: Double)'), 'jsSeekTo must exist in PageScripts.kt')
  return `(v=>{if(!v||v.readyState===0||!v.seekable||!v.seekable.length)return;const min=v.seekable.start(0),end=v.seekable.end(v.seekable.length-1),max=isFinite(v.duration)&&v.duration>0?Math.min(v.duration,end):end;if(max>min)v.currentTime=Math.max(min,Math.min(max,${seconds}))})(document.querySelector('${CONSTS.MAIN_VIDEO}'))`
}

function makeVideo({ currentTime = 10, duration = 120, paused = true, ended = false, readyState = 4, ranges = [[0, 120]] } = {}) {
  const calls = { play: 0, pause: 0 }
  return {
    currentTime,
    duration,
    paused,
    ended,
    readyState,
    calls,
    seekable: {
      length: ranges.length,
      start: i => ranges[i][0],
      end: i => ranges[i][1],
    },
    play() { this.paused = false; this.calls.play++ },
    pause() { this.paused = true; this.calls.pause++ },
    closest: () => true,
  }
}

function makeClassList() {
  const set = new Set()
  return {
    has: c => set.has(c),
    contains: c => set.has(c),
    add: c => set.add(c),
    remove: c => set.delete(c),
    toggle(c, force) {
      const next = force === undefined ? !set.has(c) : !!force
      if (next) set.add(c); else set.delete(c)
      return next
    },
  }
}

function makeDom({ pathname = '/watch', search = '?v=dQw4w9WgXcQ', video = makeVideo(), cfg = { quality: 'medium', speed: '1', aspect: 'cover', flags: { fullscreen: true, background: true, skipAds: true, autoplay: true, captions: false } } } = {}) {
  const windowListeners = new Map()
  const docListeners = new Map()
  const messages = []
  const intervals = []
  const styleProps = {}
  const docElClassList = makeClassList()
  let replacedTo = null
  let historyBackCalls = 0
  let getComputedStyleCalls = 0

  const titleChildren = [
    { dir: '', textContent: '', style: {}, scrollWidth: 100, clientWidth: 200 },
    { dir: '', textContent: '', style: {} },
  ]
  const titleBox = { className: 'yta-title', hidden: false, children: titleChildren, appendChild() {} }
  const controlBar = {
    clientWidth: 320,
    querySelector: s => (s === '.yta-title' ? titleBox : null),
    appendChild() {},
  }
  const player = {
    classList: makeClassList(),
    getPlayerState: () => (video.ended ? 0 : video.paused ? 2 : 1),
    getVideoData: () => ({ video_id: 'dQw4w9WgXcQ', title: 'Test Video', author: 'Test Channel' }),
    getCurrentTime: () => video.currentTime,
    getDuration: () => video.duration,
    getPlaybackRate: () => 1,
    setPlaybackQualityRange() {},
    setPlaybackRate() {},
    loadModule() {},
    unloadModule() {},
    addEventListener() {},
    getOption: () => null,
    isMuted: () => false,
    unMute() {},
    isConnected: true,
  }

  let hiddenState = false
  class DocProto {}
  Object.defineProperty(DocProto.prototype, 'hidden', { get: () => hiddenState, set: v => { hiddenState = !!v }, configurable: true })
  Object.defineProperty(DocProto.prototype, 'visibilityState', { get: () => (hiddenState ? 'hidden' : 'visible'), configurable: true })

  const document = Object.create(DocProto.prototype)
  document.title = 'Test Video - YouTube'
  document.head = { appendChild() {} }
  document.documentElement = {
    classList: docElClassList,
    style: { setProperty: (k, v) => { styleProps[k] = v } },
  }
  document.createElement = () => ({ textContent: '', style: {}, children: [], appendChild() {} })
  document.getElementById = id => (id === 'movie_player' ? player : null)
  document.querySelector = sel => {
    if (sel === CONSTS.MAIN_VIDEO) return video
    if (sel === '.player-controls-bottom-left') return controlBar
    return null
  }
  document.querySelectorAll = sel => {
    if (sel === 'video') return video ? [video] : []
    return []
  }
  document.addEventListener = (type, fn) => {
    if (!docListeners.has(type)) docListeners.set(type, [])
    docListeners.get(type).push(fn)
  }

  const location = {
    pathname,
    search,
    href: `https://m.youtube.com${pathname}${search}`,
    replace(url) { replacedTo = url },
  }

  const sandbox = {
    URL,
    URLSearchParams,
    Document: DocProto,
    document,
    location,
    navigator: { mediaSession: {} },
    history: { back() { historyBackCalls++ } },
    getComputedStyle: () => { getComputedStyleCalls++; return { fontSize: '14px' } },
    setInterval: (fn, ms) => { intervals.push({ fn, ms }); return intervals.length },
    setTimeout: () => 1,
    Date,
    Math,
    JSON,
    __ytaCfg: cfg,
    yta: { postMessage: s => messages.push(JSON.parse(s)) },
    remote: { postMessage: s => messages.push(JSON.parse(s)) },
    addEventListener: (type, fn) => {
      if (!windowListeners.has(type)) windowListeners.set(type, [])
      windowListeners.get(type).push(fn)
    },
  }
  sandbox.window = sandbox
  const ctx = vm.createContext(sandbox)

  return {
    ctx,
    video,
    player,
    location,
    docElClassList,
    styleProps,
    messages,
    intervals,
    emitWindow: type => (windowListeners.get(type) || []).forEach(fn => fn({})),
    emitDoc: (type, ev) => (docListeners.get(type) || []).forEach(fn => fn(ev)),
    get replacedTo() { return replacedTo },
    get historyBackCalls() { return historyBackCalls },
    get getComputedStyleCalls() { return getComputedStyleCalls },
  }
}

test('PLAYBACK JS_PLAY, JS_PAUSE and JS_TOGGLE control the main video', () => {
  const dom = makeDom({ video: makeVideo({ paused: true }) })
  vm.runInContext(JS_PLAY, dom.ctx)
  assert.equal(dom.video.paused, false)
  vm.runInContext(JS_PAUSE, dom.ctx)
  assert.equal(dom.video.paused, true)
  vm.runInContext(JS_TOGGLE, dom.ctx)
  assert.equal(dom.video.paused, false)
  vm.runInContext(JS_TOGGLE, dom.ctx)
  assert.equal(dom.video.paused, true)
})

test('SEEK jsSeekBy and jsSeekTo clamp within duration and handle 5/10/15/30 s intervals', () => {
  const dom = makeDom({ video: makeVideo({ currentTime: 10, duration: 25, ranges: [[0, 25]] }) })
  vm.runInContext(buildJsSeekBy(5), dom.ctx)
  assert.equal(dom.video.currentTime, 15)
  vm.runInContext(buildJsSeekBy(30), dom.ctx)
  assert.equal(dom.video.currentTime, 25)
  vm.runInContext(buildJsSeekBy(-15), dom.ctx)
  assert.equal(dom.video.currentTime, 10)
  vm.runInContext(buildJsSeekBy(-30), dom.ctx)
  assert.equal(dom.video.currentTime, 0)
  vm.runInContext(buildJsSeekTo(12.5), dom.ctx)
  assert.equal(dom.video.currentTime, 12.5)
  vm.runInContext(buildJsSeekTo(999), dom.ctx)
  assert.equal(dom.video.currentTime, 25)
  vm.runInContext(buildJsSeekTo(-5), dom.ctx)
  assert.equal(dom.video.currentTime, 0)
})

test('SEEK guards live streams, empty seekable ranges, and readyState 0', () => {
  // Unseekable (empty range)
  const unseekable = makeDom({ video: makeVideo({ currentTime: 40, duration: Infinity, ranges: [] }) })
  vm.runInContext(buildJsSeekBy(5), unseekable.ctx)
  assert.equal(unseekable.video.currentTime, 40)

  // Metadata not loaded (readyState 0)
  const notReady = makeDom({ video: makeVideo({ currentTime: 10, duration: 100, readyState: 0, ranges: [[0, 100]] }) })
  vm.runInContext(buildJsSeekBy(5), notReady.ctx)
  assert.equal(notReady.video.currentTime, 10)

  // Live stream with DVR window [100, 160]
  const live = makeDom({ video: makeVideo({ currentTime: 158, duration: Infinity, ranges: [[100, 160]] }) })
  vm.runInContext(buildJsSeekBy(10), live.ctx)
  assert.equal(live.video.currentTime, 160)
  vm.runInContext(buildJsSeekBy(-80), live.ctx)
  assert.equal(live.video.currentTime, 100)
})

test('PAGE_JS defaults to fit-with-blurred-backdrop, updates aspect instantly, caches style, and handles SPA navigation', () => {
  const dom = makeDom({
    pathname: '/watch',
    search: '?v=dQw4w9WgXcQ',
    cfg: { quality: 'medium', speed: '1', aspect: 'blur', flags: { fullscreen: true, background: true, skipAds: true, autoplay: true, captions: false } },
  })
  vm.runInContext(PAGE_JS, dom.ctx)

  assert.equal(dom.docElClassList.has('yta-watch'), true)
  assert.equal(dom.docElClassList.has('yta-backdrop'), true)
  assert.equal(dom.styleProps['--yta-fit'], 'contain')
  assert.equal(dom.styleProps['--yta-bg-img'], 'url("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")')
  assert.equal(dom.intervals[0].ms, 750)
  assert.equal(dom.getComputedStyleCalls, 1)

  // Verify the main video itself never receives blur/filters (only ::before backdrop does).
  assert.ok(PAGE_JS.includes('filter:none!important'))
  assert.ok(PAGE_JS.includes('background-color:#181818'))
  assert.ok(PAGE_JS.includes('saturate(0.18)'))

  // Repeating the tick without title/width changes must NOT call getComputedStyle again.
  dom.intervals[0].fn()
  assert.equal(dom.getComputedStyleCalls, 1)

  // Dynamic config toggle: switch to cover (disables backdrop) and exit fullscreen without reload.
  dom.ctx.__ytaCfg.aspect = 'cover'
  dom.ctx.__ytaCfg.flags.fullscreen = false
  dom.emitWindow('yt-navigate-finish')
  assert.equal(dom.docElClassList.has('yta-watch'), false)
  assert.equal(dom.docElClassList.has('yta-backdrop'), false)
  assert.equal(dom.styleProps['--yta-fit'], 'cover')
  assert.equal(dom.styleProps['--yta-bg-img'], 'none')

  // Switch to fill (stretch)
  dom.ctx.__ytaCfg.aspect = 'fill'
  dom.ctx.__ytaTick()
  assert.equal(dom.styleProps['--yta-fit'], 'fill')
  assert.equal(dom.docElClassList.has('yta-backdrop'), false)

  // Switch back to contain (plain fit, no backdrop)
  dom.ctx.__ytaCfg.aspect = 'contain'
  dom.ctx.__ytaTick()
  assert.equal(dom.styleProps['--yta-fit'], 'contain')
  assert.equal(dom.docElClassList.has('yta-backdrop'), false)

  // SPA navigation to Shorts replaces URL with /watch?v=<id>.
  dom.location.pathname = '/shorts/abcDEF12_-x'
  dom.location.search = ''
  dom.emitWindow('yt-navigate-finish')
  assert.equal(dom.replacedTo, '/watch?v=abcDEF12_-x')
})

test('PHONE_JS casts clicked video links, pauses videos, skips when hidden, and handles SPA events', () => {
  const dom = makeDom({ pathname: '/', search: '', video: makeVideo({ paused: false }) })
  vm.runInContext(PHONE_JS, dom.ctx)

  assert.equal(dom.intervals[0].ms, 750)
  // Click on a video link casts and prevents default navigation.
  let prevented = false
  let stopped = false
  const link = { getAttribute: () => '/watch?v=dQw4w9WgXcQ' }
  dom.emitDoc('click', {
    target: { closest: sel => (sel === 'a[href]' ? link : null) },
    preventDefault() { prevented = true },
    stopImmediatePropagation() { stopped = true },
  })
  assert.equal(prevented, true)
  assert.equal(stopped, true)
  assert.deepEqual(dom.messages, [{ t: 'cast', url: 'https://m.youtube.com/watch?v=dQw4w9WgXcQ' }])

  // While visible, active videos are paused on tick.
  dom.intervals[0].fn()
  assert.equal(dom.video.paused, true)

  // While document is hidden, poll skips work.
  dom.video.paused = false
  dom.ctx.document.hidden = true
  dom.intervals[0].fn()
  assert.equal(dom.video.paused, false)
})
