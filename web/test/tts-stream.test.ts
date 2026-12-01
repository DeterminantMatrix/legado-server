import test from 'node:test'
import assert from 'node:assert/strict'
import { HttpAudioTtsEngine, isPlayInterruptedError } from '../src/ttsEngine'
import { defaultReaderSettings } from '../src/readerSettings'

class FakeAudio {
  static instances: FakeAudio[] = []
  static playError: Error | null = null
  src = ''
  preload = ''
  playbackRate = 1
  currentTime = 0
  paused = true
  private listeners = new Map<string, Array<() => void>>()

  constructor() {
    FakeAudio.instances.push(this)
  }

  addEventListener(type: string, listener: () => void) {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener])
  }

  pause() {
    this.paused = true
  }

  play() {
    this.paused = false
    if (FakeAudio.playError) return Promise.reject(FakeAudio.playError)
    return Promise.resolve()
  }

  removeAttribute(name: string) {
    if (name === 'src') this.src = ''
  }

  load() {
    this.paused = true
  }

  emit(type: string) {
    for (const listener of this.listeners.get(type) ?? []) listener()
  }
}

class FakeEventSource {
  static instances: FakeEventSource[] = []
  readonly url: string
  private listeners = new Map<string, Array<(event: MessageEvent) => void>>()
  closed = false

  constructor(url: string) {
    this.url = url
    FakeEventSource.instances.push(this)
  }

  addEventListener(type: string, listener: (event: MessageEvent) => void) {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener])
  }

  close() {
    this.closed = true
  }

  emit(type: string, data: Record<string, unknown>) {
    for (const listener of this.listeners.get(type) ?? []) {
      listener({ data: JSON.stringify(data) } as MessageEvent)
    }
  }
}

const settings = { ...defaultReaderSettings, ttsEngine: 'edge' as const }

test('HTTP TTS session keeps one audio element and appends chunks to one session', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  const requests: string[] = []
  let sessionCount = 0

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input) => {
    const url = String(input)
    requests.push(url)
    if (url === '/api/tts/session') {
      sessionCount++
      return new Response(JSON.stringify({
        sessionId: 'session-1',
        audioUrl: '/api/tts/session/session-1/audio',
        eventsUrl: '/api/tts/session/session-1/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    if (url.endsWith('/chunks')) {
      return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  let firstEnded = 0
  let secondEnded = 0
  const errors: Error[] = []
  engine.speak('第一句测试内容。', settings, () => { firstEnded++ }, error => errors.push(error), 'replace', { chunkId: 'chunk-1', chapterIndex: 2, paragraphIndex: 0 })
  await new Promise(resolve => setTimeout(resolve, 0))
  await engine.prefetch('第二句测试内容。', settings, { chunkId: 'chunk-2', chapterIndex: 2, paragraphIndex: 0 })
  await new Promise(resolve => setTimeout(resolve, 20))

  assert.equal(sessionCount, 1)
  assert.equal(FakeAudio.instances.length, 1)
  assert.equal(FakeEventSource.instances.length, 1)
  assert.equal(requests.filter(url => url.endsWith('/chunks')).length, 2)

  const events = FakeEventSource.instances[0]
  events.emit('chunk_end', { type: 'chunk_end', sessionId: 'session-1', chunkId: 'chunk-1', audioEndMs: 1000 })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(firstEnded, 0)
  FakeAudio.instances[0].currentTime = 1
  FakeAudio.instances[0].emit('timeupdate')
  assert.equal(firstEnded, 1)

  engine.speak('第二句测试内容。', settings, () => { secondEnded++ }, error => errors.push(error), 'continue', { chunkId: 'chunk-2', chapterIndex: 2, paragraphIndex: 0 })
  events.emit('chunk_end', { type: 'chunk_end', sessionId: 'session-1', chunkId: 'chunk-2' })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(secondEnded, 1)
  assert.deepEqual(errors, [])
  engine.stop()
})

test('isPlayInterruptedError correctly detects play interruption errors', () => {
  assert.equal(isPlayInterruptedError(null), false)
  assert.equal(isPlayInterruptedError(undefined), false)
  assert.equal(isPlayInterruptedError(new Error('网络连接超时')), false)
  assert.equal(isPlayInterruptedError(new Error('The play() request was interrupted by a call to pause(). https://goo.gl/LdLk22')), true)
  assert.equal(isPlayInterruptedError(new Error('The play() request was interrupted by a new load request.')), true)

  const abortError = new Error('The play() request was canceled')
  abortError.name = 'AbortError'
  assert.equal(isPlayInterruptedError(abortError), true)
})

test('HTTP TTS engine ignores play interruption errors when interrupted by pause', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  FakeAudio.playError = new Error('The play() request was interrupted by a call to pause(). https://goo.gl/LdLk22')

  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-interrupted',
        audioUrl: '/api/tts/session/session-interrupted/audio',
        eventsUrl: '/api/tts/session/session-interrupted/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    FakeAudio.playError = null
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  const reportedErrors: Error[] = []
  engine.speak('测试被打断的音频。', settings, () => {}, err => reportedErrors.push(err), 'replace')
  await new Promise(resolve => setTimeout(resolve, 20))

  // Interruption by pause should NOT trigger onError
  assert.equal(reportedErrors.length, 0)
  engine.stop()
})

test('Calling pause during session creation avoids triggering play', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  let playCalled = false

  class GuardedAudio extends FakeAudio {
    override play() {
      playCalled = true
      return super.play()
    }
  }

  Object.assign(globalThis, { Audio: GuardedAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      await new Promise(resolve => setTimeout(resolve, 10))
      return new Response(JSON.stringify({
        sessionId: 'session-paused',
        audioUrl: '/api/tts/session/session-paused/audio',
        eventsUrl: '/api/tts/session/session-paused/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  const reportedErrors: Error[] = []
  engine.speak('测试初始暂停。', settings, () => {}, err => reportedErrors.push(err), 'replace')
  // User pauses immediately while session is connecting
  engine.pause()
  await new Promise(resolve => setTimeout(resolve, 30))

  assert.equal(playCalled, false)
  assert.equal(reportedErrors.length, 0)
  engine.stop()
})

test('Relative clock anchoring prevents deadlock over 60 consecutive drifted chunks', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-drift',
        audioUrl: '/api/tts/session/session-drift/audio',
        eventsUrl: '/api/tts/session/session-drift/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  let endedCount = 0
  const errors: Error[] = []

  // Chunk 1 starts session
  engine.speak('句子1测试内容。', settings, () => { endedCount++ }, err => errors.push(err), 'replace', { chunkId: 'chunk-1' })
  await new Promise(resolve => setTimeout(resolve, 10))

  const events = FakeEventSource.instances[FakeEventSource.instances.length - 1]
  const audio = FakeAudio.instances[FakeAudio.instances.length - 1]

  for (let i = 1; i <= 60; i++) {
    const chunkId = `chunk-${i}`
    if (i > 1) {
      engine.speak(`句子${i}测试内容。`, settings, () => { endedCount++ }, err => errors.push(err), 'continue', { chunkId })
    }
    // Server emits durationMs = 2000, audioEndMs = i * 2000
    events.emit('chunk_end', {
      type: 'chunk_end',
      sessionId: 'session-drift',
      chunkId,
      durationMs: 2000,
      audioEndMs: i * 2000,
    })
    // Simulate player clock advancing by 1.95s (50ms drift per chunk, total 3000ms drift over 60 chunks)
    audio.currentTime += 1.95
    audio.emit('timeupdate')
    assert.equal(endedCount, i, `Chunk ${i} should have completed despite accumulated drift`)
  }

  assert.equal(endedCount, 60)
  assert.equal(errors.length, 0)
  engine.stop()
})

test('Stall watchdog forces onEnd when audio clock halts near chunk end', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-stall',
        audioUrl: '/api/tts/session/session-stall/audio',
        eventsUrl: '/api/tts/session/session-stall/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  let ended = false
  engine.speak('句子测试停滞看门狗。', settings, () => { ended = true }, () => {}, 'replace', { chunkId: 'chunk-stall' })
  await new Promise(resolve => setTimeout(resolve, 10))

  const events = FakeEventSource.instances[FakeEventSource.instances.length - 1]
  const audio = FakeAudio.instances[FakeAudio.instances.length - 1]

  events.emit('chunk_end', {
    type: 'chunk_end',
    sessionId: 'session-stall',
    chunkId: 'chunk-stall',
    durationMs: 2000,
  })

  // Audio advances to 1.82s (near end: 2.0s - 0.18s), but stops moving (e.g. decoder silence/buffer underrun)
  audio.currentTime = 1.82
  audio.emit('timeupdate')
  assert.equal(ended, false, 'Should not end immediately before watchdog timeout')

  // Wait 400ms for stall watchdog
  await new Promise(resolve => setTimeout(resolve, 400))
  audio.emit('timeupdate')
  assert.equal(ended, true, 'Stall watchdog should have triggered onEnd after clock halt')

  engine.stop()
})

test('Stall watchdog triggers onEnd when audio halts 400ms before chunk end due to trailing silence', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-silence',
        audioUrl: '/api/tts/session/session-silence/audio',
        eventsUrl: '/api/tts/session/session-silence/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  let ended = false
  engine.speak('测试静音尾隙。', settings, () => { ended = true }, () => {}, 'replace', { chunkId: 'chunk-silence' })
  await new Promise(resolve => setTimeout(resolve, 10))

  const events = FakeEventSource.instances[FakeEventSource.instances.length - 1]
  const audio = FakeAudio.instances[FakeAudio.instances.length - 1]

  events.emit('chunk_end', {
    type: 'chunk_end',
    sessionId: 'session-silence',
    chunkId: 'chunk-silence',
    durationMs: 3000,
  })

  // Audio halts at 2.6s (400ms before 3.0s duration due to Edge-TTS trailing silence frames)
  audio.currentTime = 2.60
  audio.emit('timeupdate')
  assert.equal(ended, false, 'Should not end immediately before timeout')

  // Wait 400ms for stall watchdog
  await new Promise(resolve => setTimeout(resolve, 400))
  audio.emit('timeupdate')
  assert.equal(ended, true, 'Stall watchdog with 600ms window should trigger onEnd after 350ms silence')

  engine.stop()
})

test('TTS custom engine without URL safely falls back to default edge engine without errors', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  let requestedBody: any = null
  globalThis.fetch = async (input, init) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-custom-fallback',
        audioUrl: '/api/tts/session/session-custom-fallback/audio',
        eventsUrl: '/api/tts/session/session-custom-fallback/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    if (url.includes('/chunks')) {
      requestedBody = JSON.parse(String(init?.body || '{}'))
      return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const customWithoutUrlSettings = {
    ...defaultReaderSettings,
    ttsEngine: 'custom' as const,
    ttsCustomUrl: '',
  }

  const engine = new HttpAudioTtsEngine()
  let errorCaught: Error | null = null
  engine.speak('测试自定义引擎回退。', customWithoutUrlSettings, () => {}, err => { errorCaught = err }, 'replace', { chunkId: 'chunk-fb' })
  await new Promise(resolve => setTimeout(resolve, 20))

  assert.equal(errorCaught, null, 'Should not throw error')
  assert.ok(requestedBody, 'Chunk request should be submitted')
  assert.equal(requestedBody.engine, 'edge', 'Engine should fall back to edge')
  assert.equal(requestedBody.voice, defaultReaderSettings.ttsVoice)
  engine.stop()
})

test('Single-character dialogue chunk is submitted instead of silently skipped', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  const submittedTexts: string[] = []

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input, init) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-single-char',
        audioUrl: '/api/tts/session/session-single-char/audio',
        eventsUrl: '/api/tts/session/session-single-char/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    if (url.endsWith('/chunks')) {
      const body = JSON.parse(String(init?.body || '{}')) as { text: string }
      submittedTexts.push(body.text)
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  engine.speak('“嗯。”', settings, () => {}, () => {}, 'replace', { chunkId: 'chunk-single' })
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.deepEqual(submittedTexts, ['“嗯。”'])
  engine.stop()
})

test('Resume after error uses latest updated settings instead of stale failed settings', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  const submittedChunks: Array<{ engine: string; httpTtsId?: number; customUrl?: string }> = []
  let seq = 0

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input, init) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      seq++
      return new Response(JSON.stringify({
        sessionId: `session-resume-${seq}`,
        audioUrl: `/api/tts/session/session-resume-${seq}/audio`,
        eventsUrl: `/api/tts/session/session-resume-${seq}/events`,
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    if (url.endsWith('/chunks')) {
      const body = JSON.parse(String(init?.body || '{}')) as { engine: string; httpTtsId?: number; customUrl?: string }
      submittedChunks.push(body)
      if (body.engine === 'edge') {
        return new Response(JSON.stringify({ message: 'Edge 403' }), { status: 500, headers: { 'Content-Type': 'application/json' } })
      }
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  const errors: Error[] = []
  engine.speak('切换音源恢复测试。', settings, () => {}, err => errors.push(err), 'replace', { chunkId: 'chunk-r1' })
  await new Promise(resolve => setTimeout(resolve, 25))
  assert.equal(errors.length, 1)

  const switchedSettings = {
    ...defaultReaderSettings,
    ttsEngine: 'custom' as const,
    ttsHttpTtsId: 7,
    ttsCustomUrl: 'http://172.17.0.1:18767/tts?text={{speakText}}',
  }
  engine.resume(switchedSettings)
  await new Promise(resolve => setTimeout(resolve, 25))

  const lastChunk = submittedChunks[submittedChunks.length - 1]
  assert.equal(lastChunk.engine, 'custom')
  assert.equal(lastChunk.httpTtsId, 7)
  assert.equal(lastChunk.customUrl, 'http://172.17.0.1:18767/tts?text={{speakText}}')
  engine.stop()
})

test('Stream disconnect while paused does not emit error and reconnects cleanly on resume', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  let sessionCount = 0

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      sessionCount++
      return new Response(JSON.stringify({
        sessionId: `session-pause-drop-${sessionCount}`,
        audioUrl: `/api/tts/session/session-pause-drop-${sessionCount}/audio`,
        eventsUrl: `/api/tts/session/session-pause-drop-${sessionCount}/events`,
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
  })

  const engine = new HttpAudioTtsEngine()
  const errors: Error[] = []
  engine.speak('暂停超时断流测试。', settings, () => {}, err => errors.push(err), 'replace', { chunkId: 'chunk-p1' })
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(sessionCount, 1)

  engine.pause()
  const audio = FakeAudio.instances[FakeAudio.instances.length - 1]
  // 模拟暂停超过 100 秒后反代断流触发 ended
  audio.emit('ended')
  await new Promise(resolve => setTimeout(resolve, 10))
  assert.equal(errors.length, 0, 'Disconnect while paused must not report an error')

  engine.resume(settings)
  await new Promise(resolve => setTimeout(resolve, 25))
  assert.equal(sessionCount, 2, 'Resuming after paused disconnect should transparently recreate session')
  assert.equal(errors.length, 0)
  engine.stop()
})

test('Non-MP3 HTTP TTS source automatically falls back to per-chunk blob playback', async t => {
  const originalAudio = globalThis.Audio
  const originalEventSource = globalThis.EventSource
  const originalFetch = globalThis.fetch
  const originalCreateObjectURL = URL.createObjectURL
  const originalRevokeObjectURL = URL.revokeObjectURL
  let speakCalls = 0
  let revokedCount = 0

  Object.assign(globalThis, { Audio: FakeAudio, EventSource: FakeEventSource })
  URL.createObjectURL = () => 'blob:mock-wav-url'
  URL.revokeObjectURL = () => { revokedCount++ }

  globalThis.fetch = async (input) => {
    const url = String(input)
    if (url === '/api/tts/session') {
      return new Response(JSON.stringify({
        sessionId: 'session-wav',
        audioUrl: '/api/tts/session/session-wav/audio',
        eventsUrl: '/api/tts/session/session-wav/events',
      }), { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
    if (url === '/api/tts/speak') {
      speakCalls++
      return new Response(new Uint8Array([0x52, 0x49, 0x46, 0x46]), { status: 200, headers: { 'Content-Type': 'audio/wav' } })
    }
    return new Response(JSON.stringify({ accepted: true }), { status: 200, headers: { 'Content-Type': 'application/json' } })
  }
  t.after(() => {
    globalThis.Audio = originalAudio
    globalThis.EventSource = originalEventSource
    globalThis.fetch = originalFetch
    URL.createObjectURL = originalCreateObjectURL
    URL.revokeObjectURL = originalRevokeObjectURL
  })

  const wavSettings = {
    ...defaultReaderSettings,
    ttsEngine: 'custom' as const,
    ttsHttpTtsId: 99,
    ttsCustomUrl: 'http://127.0.0.1/wav-tts',
  }
  const engine = new HttpAudioTtsEngine()
  let ended = 0
  const errors: Error[] = []
  engine.speak('WAV 格式自动回退测试。', wavSettings, () => { ended++ }, err => errors.push(err), 'replace', { chunkId: 'chunk-wav-1' })
  await new Promise(resolve => setTimeout(resolve, 20))

  const events = FakeEventSource.instances[FakeEventSource.instances.length - 1]
  events.emit('tts_error', {
    type: 'error',
    sessionId: 'session-wav',
    chunkId: 'chunk-wav-1',
    message: 'UNSUPPORTED_STREAM_FORMAT:音源返回 audio/wav 非 MP3 流',
  })
  await new Promise(resolve => setTimeout(resolve, 30))

  assert.equal(speakCalls, 1)
  assert.equal(errors.length, 0)
  const audio = FakeAudio.instances[FakeAudio.instances.length - 1]
  assert.equal(audio.src, 'blob:mock-wav-url')
  audio.emit('ended')
  assert.equal(ended, 1)
  assert.ok(revokedCount >= 1)
  engine.stop()
})



