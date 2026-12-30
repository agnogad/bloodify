import { services } from 'blood-native'
import 'blood-native/entry'

// Bloodify audio service. On a device it plays through expo-audio; in the
// browser preview it falls back to an HTMLAudioElement. Streams are resolved
// with YouTube's Innertube client natively and through CORS-friendly Piped
// instances on the web.

const native = typeof document === 'undefined' && typeof require === 'function'
const cache = new Map()
const listeners = new Set()
let player = null
let webAudio = null
let statusSub = null
let ticker = null
let ended = false
let loading = false
let error = ''
let knownDuration = 0

const state = () => {
  let position = 0
  let duration = knownDuration || 0
  let playing = false
  if (player) {
    try {
      const s = player.currentStatus || {}
      position = Number(s.currentTime ?? player.currentTime ?? 0)
      duration = Number(s.duration ?? player.duration ?? duration)
      playing = Boolean(s.playing ?? player.playing)
    } catch {}
  } else if (webAudio) {
    position = Number(webAudio.currentTime || 0)
    duration = Number.isFinite(webAudio.duration) ? webAudio.duration : duration
    playing = !webAudio.paused && !webAudio.ended
  }
  return { playing, position, duration, ended, loading, error }
}

const broadcast = () => {
  const payload = JSON.stringify(state())
  for (const run of listeners) {
    try { run(payload) } catch {}
  }
}

const ensureTicker = () => {
  if (ticker) return
  ticker = setInterval(() => {
    if (listeners.size === 0) { clearInterval(ticker); ticker = null; return }
    const s = state()
    if (s.playing || s.loading) broadcast()
  }, 250)
}

const pipedHosts = [
  'https://pipedapi.ducks.party',
  'https://api.piped.private.coffee',
  'https://pipedapi.kavin.rocks',
  'https://pipedapi.adminforge.de',
  'https://pipedapi.reallyaweso.me',
  'https://pipedapi.vyper.me',
]

const invidiousHosts = [
  'https://invidious.f5.si',
  'https://invidious.ducks.party',
  'https://invidious.nerdvpn.de',
  'https://inv.nadeko.net',
  'https://yewtu.be',
]

async function fetchJson(url, options = {}, ms = 7000) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), ms)
  try {
    const response = await fetch(url, { ...options, signal: controller.signal })
    if (!response.ok) throw new Error(`${response.status}`)
    return await response.json()
  } finally {
    clearTimeout(timer)
  }
}

function ytAudioOf(data) {
  const formats = [
    ...(data?.streamingData?.adaptiveFormats || []),
    ...(data?.streamingData?.formats || []),
  ]
  const audio = formats.filter((f) => String(f.mimeType || '').startsWith('audio/') && f.url)
  if (audio.length === 0) return null
  const score = (f) => {
    const mime = String(f.mimeType || '')
    let s = Number(f.bitrate || 0)
    if (mime.includes('mp4')) s += 40_000_000
    if (mime.includes('opus')) s -= 10_000_000
    if (String(f.mimeType || '').includes('audio/webm')) s -= 5_000_000
    return s
  }
  audio.sort((a, b) => score(b) - score(a))
  return audio[0]
}

const INNERTUBE_CLIENTS = [
  {
    name: 'ANDROID_VR',
    version: '1.62.27',
    extra: { androidSdkVersion: 32, deviceModel: 'Quest 3', osName: 'Android', osVersion: '12' },
    headers: {
      'user-agent': 'com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12; en_US; Quest 3 Build/SQ3A.220605.009.A1) gzip',
      'x-youtube-client-name': '28',
      'x-youtube-client-version': '1.62.27',
    },
  },
  {
    name: 'IOS',
    version: '20.10.4',
    extra: { deviceMake: 'Apple', deviceModel: 'iPhone16,2', osName: 'iPhone', osVersion: '18.3.2.22D82' },
    headers: {
      'user-agent': 'com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)',
      'x-youtube-client-name': '5',
      'x-youtube-client-version': '20.10.4',
    },
  },
  {
    name: 'ANDROID',
    version: '19.44.38',
    extra: { androidSdkVersion: 30, deviceModel: 'Pixel 7', osName: 'Android', osVersion: '11' },
    headers: {
      'user-agent': 'com.google.android.youtube/19.44.38 (Linux; U; Android 11; en_US; Pixel 7 Build/RP1A.200720.009) gzip',
      'x-youtube-client-name': '3',
      'x-youtube-client-version': '19.44.38',
    },
  },
  {
    name: 'WEB_EMBEDDED_PLAYER',
    version: '1.20250212.01.00',
    extra: { clientScreen: 'EMBED' },
    embed: true,
    headers: {
      'user-agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36',
      'x-youtube-client-name': '56',
      'x-youtube-client-version': '1.20250212.01.00',
    },
  },
  {
    name: 'TVHTML5_SIMPLY_EMBEDDED_PLAYER',
    version: '2.0',
    extra: { clientScreen: 'EMBED' },
    embed: true,
    headers: {
      'user-agent': 'Mozilla/5.0 (SMART-TV; Linux; Tizen 7.0) AppleWebKit/537.36 (KHTML, like Gecko) SamsungBrowser/5.0 Chrome/106.0.0.0 TV Safari/537.36',
      'x-youtube-client-name': '85',
      'x-youtube-client-version': '2.0',
    },
  },
  {
    name: 'WEB',
    version: '2.20250212.01.00',
    extra: {},
    headers: {
      'user-agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36',
      'x-youtube-client-name': '1',
      'x-youtube-client-version': '2.20250212.01.00',
    },
  },
]

async function innertubeClient(id, cfg, ms = 6500) {
  const client = {
    clientName: cfg.name,
    clientVersion: cfg.version,
    hl: 'en',
    gl: 'US',
    ...cfg.extra,
  }
  const context = { client }
  if (cfg.embed) {
    context.thirdParty = { embedUrl: 'https://www.youtube.com/' }
  }
  const body = { context, videoId: id, contentCheckOk: true, racyCheckOk: true }
  const headers = {
    'content-type': 'application/json',
    origin: 'https://www.youtube.com',
    referer: `https://www.youtube.com/watch?v=${encodeURIComponent(id)}`,
    ...cfg.headers,
  }
  let data
  try {
    data = await fetchJson('https://www.youtube.com/youtubei/v1/player?prettyPrint=false', {
      method: 'POST',
      headers,
      body: JSON.stringify(body),
    }, ms)
  } catch (e) {
    throw e
  }
  const status = data?.playabilityStatus?.status
  const best = ytAudioOf(data)
  if (!best) {
    const reason = data?.playabilityStatus?.reason || status || 'No audio stream found'
    const err = new Error(String(reason))
    if (status === 'LOGIN_REQUIRED') err.loginRequired = true
    throw err
  }
  if (status && status !== 'OK' && status !== 'LIVE_STREAM_OFFLINE') {
    // Some age/region restricted videos still expose a stream; use it.
  }
  return {
    url: best.url,
    duration: Number(data?.videoDetails?.lengthSeconds || 0) || Math.round(Number(best.approxDurationMs || 0) / 1000),
    title: data?.videoDetails?.title || '',
    artist: data?.videoDetails?.author || '',
    source: 'youtube',
  }
}

async function nativeStream(id) {
  const attempts = INNERTUBE_CLIENTS.map((cfg) => innertubeClient(id, cfg))
  try {
    return await firstSuccess(attempts)
  } catch (e) {
    throw e || new Error('Could not find an audio stream for this song.')
  }
}

function firstSuccess(tasks) {
  return new Promise((resolve, reject) => {
    let pending = tasks.length
    if (pending === 0) {
      reject(new Error('No stream found'))
      return
    }
    let lastError = null
    let settled = false
    for (const task of tasks) {
      task.then(
        (value) => {
          if (!settled) {
            settled = true
            resolve(value)
          }
        },
        (err) => {
          lastError = err
          pending -= 1
          if (pending === 0 && !settled) reject(lastError || new Error('No stream found'))
        },
      )
    }
  })
}

function pickAudioFormats(streams) {
  return streams
    .filter((s) => s && s.url)
    .sort((a, b) => {
      const am = String(a.mimeType || '').includes('mp4') ? 1 : 0
      const bm = String(b.mimeType || '').includes('mp4') ? 1 : 0
      return (bm - am) || (Number(b.bitrate || 0) - Number(a.bitrate || 0))
    })
}

async function pipedHostStream(host, id) {
  const data = await fetchJson(`${host}/streams/${encodeURIComponent(id)}`, {}, 3000)
  const streams = pickAudioFormats(data?.audioStreams || [])
  if (streams.length === 0) throw new Error('No audio stream')
  const best = streams[0]
  return {
    url: best.url,
    duration: Number(data?.duration || best.duration || 0),
    title: data?.title || '',
    artist: data?.uploader || '',
    source: 'piped',
  }
}

async function invidiousHostStream(host, id) {
  const data = await fetchJson(`${host}/api/v1/videos/${encodeURIComponent(id)}`, {}, 3500)
  const streams = pickAudioFormats(data?.adaptiveFormats || [])
  if (streams.length === 0) throw new Error('No audio stream')
  const best = streams[0]
  return {
    url: best.url,
    duration: Number(data?.lengthSeconds || 0),
    title: data?.title || '',
    artist: data?.author || '',
    source: 'invidious',
  }
}

async function alternateStreams(id) {
  const tasks = [
    ...pipedHosts.map((host) => pipedHostStream(host, id)),
    ...invidiousHosts.map((host) => invidiousHostStream(host, id)),
  ]
  try {
    return await firstSuccess(tasks)
  } catch (e) {
    throw e || new Error('Could not find an audio stream for this song.')
  }
}

function normalizeText(value) {
  return String(value || '')
    .toLowerCase()
    .replace(/\([^)]*\)|\[[^\]]*\]/g, ' ')
    .replace(/\b(official|video|audio|lyrics?|hd|hq|4k|remaster(ed)?|version|feat\.?|ft\.?|music)\b/g, ' ')
    .replace(/[^a-z0-9\s]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
}

function scoreAudiusTrack(track, title, artist, wantDuration) {
  const hayTitle = normalizeText(track?.title)
  const hayArtist = normalizeText(track?.user?.name)
  const wantTitle = normalizeText(title)
  const wantArtist = normalizeText(artist)
  let score = 0
  if (wantTitle) {
    if (hayTitle === wantTitle) score += 80
    else if (hayTitle.includes(wantTitle) || wantTitle.includes(hayTitle)) score += 45
    const words = wantTitle.split(' ').filter((w) => w.length > 2)
    let hits = 0
    for (const w of words) if (hayTitle.includes(w)) hits += 1
    if (words.length > 0) score += Math.round((hits / words.length) * 35)
  }
  if (wantArtist) {
    const artistWords = wantArtist.split(/[,\s]+/).filter((w) => w.length > 2)
    let hits = 0
    for (const w of artistWords) if (hayArtist.includes(w) || hayTitle.includes(w)) hits += 1
    if (artistWords.length > 0) score += Math.round((hits / artistWords.length) * 15)
  }
  if (/remix|bootleg|cover|sped up|slowed|nightcore|8d/i.test(String(track?.title || ''))) {
    if (!/remix|bootleg|cover|sped up|slowed|nightcore|8d/i.test(String(title || ''))) score -= 12
  }
  if (track?.is_stream_gated) score -= 60
  if (track?.is_delete) score -= 100
  const dur = Number(track?.duration || 0)
  if (wantDuration > 0 && dur > 0) {
    const diff = Math.abs(dur - wantDuration)
    if (diff <= 4) score += 12
    else if (diff > 90) score -= 6
  }
  const plays = Number(track?.play_count || 0)
  if (plays > 0) score += Math.min(6, Math.log10(plays + 1))
  return score
}

async function audiusStream(title, artist, wantDuration = 0) {
  const cleanTitle = String(title || '').trim()
  if (!cleanTitle) throw new Error('No title to match a fallback stream')
  const queries = []
  const full = `${cleanTitle} ${artist || ''}`.trim()
  queries.push(full)
  if (cleanTitle !== full) queries.push(cleanTitle)
  const seen = new Set()
  let best = null
  let bestScore = -Infinity
  for (const query of queries.slice(0, 2)) {
    let data
    try {
      data = await fetchJson(
        `https://api.audius.co/v1/tracks/search?query=${encodeURIComponent(query)}&limit=12&app_name=Bloodify`,
        {},
        8000,
      )
    } catch {
      continue
    }
    for (const track of data?.data || []) {
      const id = track?.id
      if (!id || seen.has(id)) continue
      seen.add(id)
      const s = scoreAudiusTrack(track, cleanTitle, artist, wantDuration)
      if (s > bestScore) {
        bestScore = s
        best = track
      }
    }
    if (best && bestScore >= 60) break
  }
  if (!best) throw new Error('No fallback stream found')
  return {
    url: `https://api.audius.co/v1/tracks/${encodeURIComponent(best.id)}/stream?app_name=Bloodify`,
    duration: Number(best.duration || 0),
    title: best.title || cleanTitle,
    artist: best?.user?.name || artist || '',
    source: 'audius',
    fallback: true,
  }
}

services.add('audio', {
  async resolve(id, title = '', artist = '', duration = 0) {
    const key = String(id || '')
    if (!key) throw new Error('Missing video id')
    const hit = cache.get(key)
    if (hit && Date.now() - hit.at < 20 * 60 * 1000) return hit.value
    let value = null
    let firstError = null
    const attempts = []
    if (native) attempts.push(() => nativeStream(key))
    attempts.push(() => alternateStreams(key))
    if (String(title || '').trim()) {
      const dur = Number(duration || 0)
      attempts.push(() => audiusStream(title, artist, dur))
    }
    for (const attempt of attempts) {
      try {
        value = await attempt()
        if (value && value.url) break
      } catch (e) {
        if (!firstError) firstError = e
      }
    }
    if (!value || !value.url) {
      throw firstError || new Error('Could not find an audio stream for this song.')
    }
    cache.set(key, { at: Date.now(), value })
    if (cache.size > 80) {
      const oldest = cache.keys().next().value
      cache.delete(oldest)
    }
    return value
  },

  async load(url, autoplay = true, duration = 0) {
    console.log('[audio] load', String(url).slice(0,80), autoplay, duration)
    ended = false
    loading = true
    error = ''
    knownDuration = Number(duration || 0)
    if (native) {
      const { createAudioPlayer, setAudioModeAsync } = require('expo-audio')
      try {
        await setAudioModeAsync({ playsInSilentMode: true, shouldPlayInBackground: true, interruptionMode: 'doNotMix' })
      } catch {}
      if (!player) {
        player = createAudioPlayer({ uri: url }, { updateInterval: 250 })
        statusSub = player.addListener('playbackStatusUpdate', (status) => {
          if (status?.didJustFinish) {
            ended = true
            broadcast()
          } else if (status?.isLoaded) {
            loading = false
            if (status.duration > 0) knownDuration = status.duration
          }
          if (status?.error) error = String(status.error)
        })
      } else {
        player.replace({ uri: url })
      }
      try {
        if (autoplay) player.play()
      } catch (e) {
        error = String(e?.message || e)
      }
      loading = false
      broadcast()
      ensureTicker()
      return { ok: true }
    }
    if (webAudio) {
      try { webAudio.pause() } catch {}
      webAudio.src = ''
    }
    webAudio = new Audio()
    webAudio.preload = 'auto'
    webAudio.src = url
    webAudio.addEventListener('loadedmetadata', () => {
      if (Number.isFinite(webAudio.duration) && webAudio.duration > 0) knownDuration = webAudio.duration
      loading = false
      broadcast()
    })
    webAudio.addEventListener('playing', () => { loading = false; broadcast() })
    webAudio.addEventListener('pause', () => broadcast())
    webAudio.addEventListener('waiting', () => { loading = true; broadcast() })
    webAudio.addEventListener('canplay', () => { loading = false; broadcast() })
    webAudio.addEventListener('ended', () => { ended = true; loading = false; broadcast() })
    webAudio.addEventListener('error', () => {
      console.log('[audio] error', webAudio?.error?.code, webAudio?.error?.message)
      loading = false
      error = 'Playback failed. The stream may have expired.'
      broadcast()
    })
    try {
      if (autoplay) await webAudio.play()
      console.log('[audio] play ok', autoplay, webAudio.paused, webAudio.currentTime)
      loading = false
    } catch (e) {
      loading = false
      error = String(e?.message || e)
    }
    ensureTicker()
    broadcast()
    return { ok: !error, error }
  },

  play() {
    if (player) {
      try { player.play() } catch (e) { error = String(e?.message || e) }
    } else if (webAudio) {
      webAudio.play().catch((e) => { error = String(e?.message || e); broadcast() })
    }
    broadcast()
    return { ok: true }
  },

  pause() {
    if (player) {
      try { player.pause() } catch {}
    } else if (webAudio) {
      try { webAudio.pause() } catch {}
    }
    broadcast()
    return { ok: true }
  },

  async seek(seconds) {
    const at = Math.max(0, Number(seconds || 0))
    ended = false
    if (player) {
      try { await player.seekTo(at) } catch {}
    } else if (webAudio) {
      try { webAudio.currentTime = at } catch {}
    }
    broadcast()
    return { ok: true }
  },

  stop() {
    ended = false
    if (player) {
      try { player.pause() } catch {}
      try { player.replace(null) } catch {}
    }
    if (webAudio) {
      try { webAudio.pause() } catch {}
    }
    loading = false
    broadcast()
    return { ok: true }
  },

  current() {
    return state()
  },

  addListener(_event, run) {
    listeners.add(run)
    ensureTicker()
    try { run(JSON.stringify(state())) } catch {}
    return { remove() { listeners.delete(run) } }
  },
})
