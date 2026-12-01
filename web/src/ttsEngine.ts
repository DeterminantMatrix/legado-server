import { api, TtsSessionChunkRequest } from './api'
import { ensureValidTtsSettings, ReaderSettings } from './readerSettings'
import i18n from './i18n'

export type TtsPlayState = 'idle' | 'buffering' | 'playing' | 'paused'
export type TtsSpeakMode = 'replace' | 'continue'
export type TtsChunkContext = {
  chunkId?: string
  chapterIndex?: number
  paragraphIndex?: number
}

const UNSUPPORTED_STREAM_FORMAT_PREFIX = 'UNSUPPORTED_STREAM_FORMAT:'

/**
 * 过滤纯空白与纯标点片段（如单独的 `"` 或 `。`），防止向后端发送 0 字节无效请求；
 * 同时保留有效单字对话（如 `“嗯。”`、`“好。”`、`“走！”`）。
 */
export function isEffectiveText(text: string): boolean {
  if (!text) return false
  const stripped = text.replace(
    /[\s\u0000-\u002F\u003A-\u0040\u005B-\u0060\u007B-\u00BF\u2000-\u206F\u2018\u2019\u201C\u201D\u3000-\u303F\uFF00-\uFFEF]/g,
    '',
  )
  return stripped.length >= 1
}

export interface ITtsEngine {
  speak(
    text: string,
    settings: ReaderSettings,
    onEnd: () => void,
    onError: (err: Error) => void,
    mode?: TtsSpeakMode,
    context?: TtsChunkContext,
  ): void
  pause(): void
  resume(latestSettings?: ReaderSettings): void
  stop(): void
}

/**
 * Web Speech API 本地系统语音引擎
 */
export class WebSpeechEngine implements ITtsEngine {
  private currentUtterance: SpeechSynthesisUtterance | null = null
  private watchdogTimer: number | null = null
  private onEndCb: (() => void) | null = null
  private onErrorCb: ((err: Error) => void) | null = null

  speak(
    text: string,
    settings: ReaderSettings,
    onEnd: () => void,
    onError: (err: Error) => void,
    _mode: TtsSpeakMode = 'replace',
    _context?: TtsChunkContext,
  ): void {
    this.stop()
    if (!isEffectiveText(text.trim())) {
      setTimeout(onEnd, 0)
      return
    }
    if (!('speechSynthesis' in window)) {
      onError(new Error(i18n.t('tts.webSpeechNotSupported', '当前浏览器不支持 Web Speech 语音合成')))
      return
    }

    this.onEndCb = onEnd
    this.onErrorCb = onError

    const utterance = new SpeechSynthesisUtterance(text)
    utterance.rate = Math.max(0.5, Math.min(2.5, settings.ttsSpeed))
    utterance.pitch = Math.max(0.5, Math.min(1.5, settings.ttsPitch))

    if (settings.ttsVoice) {
      const voices = window.speechSynthesis.getVoices()
      const matched = voices.find(v => v.voiceURI === settings.ttsVoice || v.name === settings.ttsVoice)
      if (matched) {
        utterance.voice = matched
      } else {
        utterance.lang = 'zh-CN'
      }
    } else {
      utterance.lang = 'zh-CN'
    }

    utterance.onend = () => {
      if (this.currentUtterance !== utterance) return
      this.clearWatchdog()
      this.currentUtterance = null
      const cb = this.onEndCb
      this.onEndCb = null
      this.onErrorCb = null
      cb?.()
    }

    utterance.onerror = (e) => {
      if (this.currentUtterance !== utterance) return
      this.clearWatchdog()
      this.currentUtterance = null
      const errCb = this.onErrorCb
      this.onEndCb = null
      this.onErrorCb = null
      if (e.error !== 'canceled' && e.error !== 'interrupted') {
        errCb?.(new Error(i18n.t('tts.playbackError', '语音播放异常: {{error}}', { error: e.error })))
      }
    }

    this.currentUtterance = utterance
    window.speechSynthesis.speak(utterance)
    this.startWatchdog()
  }

  pause(): void {
    if ('speechSynthesis' in window && window.speechSynthesis.speaking) {
      window.speechSynthesis.pause()
    }
  }

  resume(_latestSettings?: ReaderSettings): void {
    if ('speechSynthesis' in window && window.speechSynthesis.paused) {
      window.speechSynthesis.resume()
    }
  }

  stop(): void {
    this.clearWatchdog()
    this.currentUtterance = null
    this.onEndCb = null
    this.onErrorCb = null
    if ('speechSynthesis' in window) {
      window.speechSynthesis.cancel()
    }
  }

  // 绕过 Chrome 连续朗读约 15 秒自动卡死的已知问题
  private startWatchdog() {
    this.clearWatchdog()
    this.watchdogTimer = window.setInterval(() => {
      if ('speechSynthesis' in window && window.speechSynthesis.speaking && !window.speechSynthesis.paused) {
        window.speechSynthesis.pause()
        window.speechSynthesis.resume()
      }
    }, 10000)
  }

  private clearWatchdog() {
    if (this.watchdogTimer !== null) {
      window.clearInterval(this.watchdogTimer)
      this.watchdogTimer = null
    }
  }
}

export function isPlayInterruptedError(err: unknown): boolean {
  if (!err) return false
  if (typeof DOMException !== 'undefined' && err instanceof DOMException && err.name === 'AbortError') return true
  if (err instanceof Error) {
    if (err.name === 'AbortError') return true
    const msg = err.message.toLowerCase()
    if (msg.includes('interrupted by a call to pause') || msg.includes('interrupted by a new load request')) {
      return true
    }
  }
  return false
}

/**
 * HTTP / Edge-TTS 音频引擎：
 * - MP3 音源默认走单流长连接 + 滑动窗口预取（无缝零间隔）；
 * - 若自定义 HTTP 音源返回 WAV/OGG 等非 MP3 格式，自动回退到单句 Blob 预取播放模式；
 * - 支持暂停超时断流后无感重建会话续播，以及报错恢复时自动采纳最新设置。
 */
export class HttpAudioTtsEngine implements ITtsEngine {
  private audio: HTMLAudioElement | null = null
  private sessionId: string | null = null
  private sessionSettingsKey: string | null = null
  private sessionPromise: Promise<void> | null = null
  private sessionAbortController: AbortController | null = null
  private eventSource: EventSource | null = null
  private generation = 0
  private itemSequence = 0
  private pendingItems: StreamItem[] = []
  private submittedItems = new Set<string>()
  private completedItems = new Set<string>()
  private readyItems = new Map<string, { audioEndMs: number | null; durationMs: number | null }>()
  private callbacks = new Map<string, { onEnd: () => void; onError: (err: Error) => void }>()
  private currentItemId: string | null = null
  private currentItem: StreamItem | null = null
  private currentSettings: ReaderSettings | null = null
  private currentItemAnchorMs: number | null = null
  private lastPlaybackCurrentTime = -1
  private lastPlaybackAdvanceAt = 0
  private lastError: Error | null = null
  private recoveryAttempts = 0
  private playbackTimer: number | null = null
  private isPaused = false
  private needsReconnectOnResume = false

  // 非 MP3 音源自动切换单句 Blob 播放模式
  private blobModeSettingsKeys = new Set<string>()
  private isBlobMode = false
  private blobPrefetchCache = new Map<string, Promise<Blob>>()
  private activeBlobUrl: string | null = null
  private blobAbortController: AbortController | null = null

  private getAudio(): HTMLAudioElement {
    if (!this.audio) {
      this.audio = new Audio()
      this.audio.preload = 'auto'
      this.audio.addEventListener('error', () => {
        if (this.isBlobMode) {
          if (!this.currentItemId || this.isPaused) return
          const err = this.audio?.error
          this.reportError(new Error(err?.message || i18n.t('tts.audioPlaybackError', '音频播放遇到错误')))
          return
        }
        if (!this.sessionId) return
        if (this.isPaused) {
          // 暂停期间反代/Cloudflare 空闲断流：静默标记，恢复播放时无感重连
          this.markStreamDisconnectedWhilePaused()
          return
        }
        const err = this.audio?.error
        this.recoverOrReport(new Error(err?.message || i18n.t('tts.audioPlaybackError', '音频播放遇到错误')))
      })
      this.audio.addEventListener('ended', () => {
        this.stopPlaybackMonitor()
        if (this.isBlobMode) {
          this.finishCurrentBlobItem()
          return
        }
        if (this.isPaused) {
          this.markStreamDisconnectedWhilePaused()
          return
        }
        this.recoverOrReport(new Error(i18n.t('tts.streamUnexpectedEnd', '音频流意外结束')))
      })
      this.audio.addEventListener('play', () => {
        if (!this.isBlobMode) this.startPlaybackMonitor()
      })
      this.audio.addEventListener('playing', () => {
        if (!this.isBlobMode) {
          this.startPlaybackMonitor()
          this.drainPlayback()
        }
      })
      this.audio.addEventListener('pause', () => this.stopPlaybackMonitor())
      this.audio.addEventListener('waiting', () => {
        if (this.isBlobMode) return
        this.drainPlayback()
        if (!this.isPaused && this.sessionId) {
          this.audio?.play().catch(err => {
            if (isPlayInterruptedError(err)) return
          })
        }
      })
      this.audio.addEventListener('stalled', () => {
        if (this.isBlobMode) return
        this.drainPlayback()
        if (!this.isPaused && this.sessionId) {
          this.audio?.play().catch(err => {
            if (isPlayInterruptedError(err)) return
          })
        }
      })
      this.audio.addEventListener('timeupdate', () => {
        if (!this.isBlobMode) this.drainPlayback()
      })
    }
    return this.audio
  }

  private markStreamDisconnectedWhilePaused() {
    this.needsReconnectOnResume = true
    this.eventSource?.close()
    this.eventSource = null
    this.sessionId = null
    this.sessionPromise = null
    this.stopPlaybackMonitor()
  }

  private startPlaybackMonitor() {
    this.stopPlaybackMonitor()
    this.playbackTimer = window.setInterval(() => {
      if (this.isBlobMode) return
      if (this.audio && !this.audio.paused) {
        this.drainPlayback()
        if (
          !this.isPaused &&
          this.sessionId &&
          this.lastPlaybackAdvanceAt > 0 &&
          Date.now() - this.lastPlaybackAdvanceAt > 500
        ) {
          this.audio.play().catch(err => {
            if (isPlayInterruptedError(err)) return
          })
        }
      } else if (this.audio && this.audio.paused && !this.isPaused && this.sessionId && this.currentItemId) {
        if (this.readyItems.has(this.currentItemId)) {
          this.audio.play().catch(err => {
            if (isPlayInterruptedError(err)) return
          })
        }
      }
    }, 100)
  }

  private stopPlaybackMonitor() {
    if (this.playbackTimer !== null) {
      window.clearInterval(this.playbackTimer)
      this.playbackTimer = null
    }
  }

  async prefetch(text: string, rawSettings: ReaderSettings, context: TtsChunkContext = {}): Promise<void> {
    const clean = text.trim()
    if (!isEffectiveText(clean)) return
    const settings = ensureValidTtsSettings(rawSettings)
    const settingsKey = this.getSettingsKey(settings)

    if (this.isBlobMode || this.blobModeSettingsKeys.has(settingsKey)) {
      const cacheKey = this.getCacheKey(clean, settings)
      if (!this.blobPrefetchCache.has(cacheKey)) {
        const req = this.createChunkRequest(context.chunkId || `prefetch-${++this.itemSequence}`, clean, settings, context)
        const task = this.fetchBlobForRequest(req)
        task.catch(() => {
          this.blobPrefetchCache.delete(cacheKey)
        })
        this.blobPrefetchCache.set(cacheKey, task)
        if (this.blobPrefetchCache.size > 16) {
          const oldestKey = this.blobPrefetchCache.keys().next().value
          if (oldestKey) this.blobPrefetchCache.delete(oldestKey)
        }
      }
      return
    }

    if (!this.sessionId && !this.sessionPromise) return
    const key = this.getCacheKey(clean, settings)
    const chunkId = context.chunkId || ''
    if (
      this.pendingItems.some(item => item.key === key || (chunkId && item.id === chunkId)) ||
      this.currentItem?.key === key ||
      (chunkId && this.submittedItems.has(chunkId))
    ) {
      return
    }
    const item = this.createItem(clean, settings, context)
    this.pendingItems.push(item)
    if (this.sessionId && this.sessionSettingsKey === settingsKey) {
      await this.submitItem(item, this.generation)
    }
  }

  speak(
    text: string,
    rawSettings: ReaderSettings,
    onEnd: () => void,
    onError: (err: Error) => void,
    mode: TtsSpeakMode = 'replace',
    context: TtsChunkContext = {},
  ): void {
    const clean = text.trim()
    if (!isEffectiveText(clean)) {
      setTimeout(onEnd, 0)
      return
    }
    const settings = ensureValidTtsSettings(rawSettings)
    const settingsKey = this.getSettingsKey(settings)

    if (this.blobModeSettingsKeys.has(settingsKey)) {
      this.speakInBlobMode(clean, settings, onEnd, onError, mode, context)
      return
    }

    if (
      this.isBlobMode ||
      mode === 'replace' ||
      (this.sessionId && this.sessionSettingsKey !== settingsKey)
    ) {
      this.resetSession()
    }
    this.isBlobMode = false
    this.isPaused = false
    this.needsReconnectOnResume = false
    this.getAudio()

    const key = this.getCacheKey(clean, settings)
    const item = this.takePendingItem(key) ?? this.createItem(clean, settings, context)
    const previousItemId = this.currentItemId
    if (previousItemId !== item.id) {
      this.currentItemAnchorMs = this.audio && Number.isFinite(this.audio.currentTime) ? this.audio.currentTime * 1000 : null
      this.lastPlaybackCurrentTime = this.currentItemAnchorMs ?? -1
      this.lastPlaybackAdvanceAt = Date.now()
    }
    this.currentItemId = item.id
    this.currentItem = item
    this.currentSettings = settings
    if (mode === 'replace' || previousItemId !== item.id) this.recoveryAttempts = 0
    this.lastError = null
    this.callbacks.set(item.id, { onEnd, onError })
    if (this.completedItems.has(item.id)) {
      this.completedItems.delete(item.id)
      setTimeout(onEnd, 0)
      return
    }
    if (this.readyItems.has(item.id)) this.drainPlayback()

    if (!this.sessionId) {
      this.pendingItems = [item, ...this.pendingItems.filter(pending => pending.id !== item.id)]
      if (!this.sessionPromise) this.startSession(settings)
    } else {
      void this.submitItem(item, this.generation)
    }
  }

  pause(): void {
    this.isPaused = true
    this.audio?.pause()
    if (!this.isBlobMode && this.sessionId) {
      void api.controlTtsSession(this.sessionId, 'pause').catch(() => undefined)
    }
  }

  resume(latestSettings?: ReaderSettings): void {
    this.isPaused = false
    const effectiveLatest = latestSettings ? ensureValidTtsSettings(latestSettings) : undefined
    const settingsChanged = Boolean(
      effectiveLatest &&
      this.currentSettings &&
      this.getSettingsKey(effectiveLatest) !== this.getSettingsKey(this.currentSettings),
    )

    if (this.lastError || this.needsReconnectOnResume || settingsChanged || (!this.isBlobMode && !this.sessionId && !this.sessionPromise)) {
      this.restartCurrentItem(effectiveLatest)
      return
    }

    if (!this.isBlobMode && this.sessionId) {
      void api.controlTtsSession(this.sessionId, 'resume').catch(() => undefined)
    }
    this.audio?.play().catch(err => {
      if (isPlayInterruptedError(err)) return
      this.reportError(err instanceof Error ? err : new Error(i18n.t('tts.cannotContinuePlayback', '无法继续播放音频')))
    })
  }

  stop(): void {
    this.resetSession()
  }

  clearPreloadCache(): void {
    this.pendingItems = []
    this.blobPrefetchCache.clear()
  }

  private getCacheKey(text: string, settings: ReaderSettings): string {
    return `${settings.ttsEngine}:${settings.ttsHttpTtsId ?? ''}:${settings.ttsCustomUrl ?? ''}:${settings.ttsVoice}:${settings.ttsSpeed}:${settings.ttsPitch}:${text}`
  }

  private getSettingsKey(settings: ReaderSettings): string {
    return `${settings.ttsEngine}:${settings.ttsVoice}:${settings.ttsSpeed}:${settings.ttsPitch}:${settings.ttsHttpTtsId}:${settings.ttsCustomUrl}:${settings.ttsCustomHeader}:${settings.ttsCustomMethod}:${settings.ttsCustomBody}`
  }

  private createItem(text: string, settings: ReaderSettings, context: TtsChunkContext = {}): StreamItem {
    const id = context.chunkId || `client-${++this.itemSequence}`
    return {
      id,
      text,
      context,
      key: this.getCacheKey(text, settings),
      request: this.createChunkRequest(id, text, settings, context),
    }
  }

  private createChunkRequest(id: string, text: string, settings: ReaderSettings, context: TtsChunkContext): TtsSessionChunkRequest {
    const ratePercent = Math.round((settings.ttsSpeed - 1.0) * 100)
    const pitchHz = Math.round((settings.ttsPitch - 1.0) * 50)
    return {
      chunkId: id,
      text,
      chapterIndex: context.chapterIndex ?? -1,
      paragraphIndex: context.paragraphIndex ?? -1,
      engine: settings.ttsEngine,
      voice: settings.ttsVoice || 'zh-CN-XiaoxiaoNeural',
      rate: ratePercent,
      pitch: pitchHz,
      httpTtsId: settings.ttsHttpTtsId,
      customUrl: settings.ttsCustomUrl,
      customHeader: settings.ttsCustomHeader,
      customMethod: settings.ttsCustomMethod,
      customBody: settings.ttsCustomBody,
    }
  }

  private takePendingItem(key: string): StreamItem | undefined {
    const index = this.pendingItems.findIndex(item => item.key === key)
    if (index < 0) return undefined
    const [item] = this.pendingItems.splice(index, 1)
    return item
  }

  private async startSession(settings: ReaderSettings): Promise<void> {
    const generation = ++this.generation
    const abortController = new AbortController()
    this.sessionAbortController = abortController
    this.sessionSettingsKey = this.getSettingsKey(settings)
    this.sessionPromise = api.createTtsSession(abortController.signal)
      .then(async session => {
        if (generation !== this.generation) {
          void api.deleteTtsSession(session.sessionId).catch(() => undefined)
          return
        }
        this.sessionId = session.sessionId
        this.eventSource = this.openEvents(session.eventsUrl, generation)
        const audio = this.getAudio()
        audio.src = session.audioUrl
        audio.playbackRate = 1.0

        // 先发起音频流连接（后端会等待首连接附着后再推帧，防止开头丢帧），同时提交分片
        let playPromise: Promise<void> | null = null
        if (!this.isPaused) {
          playPromise = audio.play().catch(err => {
            if (isPlayInterruptedError(err)) return
            this.reportError(err instanceof Error ? err : new Error(i18n.t('tts.cannotPlayAudioCheckNetwork', '无法播放音频，请检查网络或点击页面授予音频权限')))
          })
        }

        const items = [...this.pendingItems]
        this.pendingItems = []
        for (const item of items) await this.submitItem(item, generation)
        if (generation !== this.generation) return
        if (this.isPaused) return
        if (playPromise) await playPromise
      })
      .catch(error => {
        if (generation === this.generation) {
          this.reportError(error instanceof Error ? error : new Error(i18n.t('tts.createStreamFailed', '创建 TTS 音频流失败')))
        }
      })
      .finally(() => {
        if (generation === this.generation) {
          this.sessionPromise = null
          this.sessionAbortController = null
        }
      })
  }

  private async submitItem(item: StreamItem, generation: number): Promise<void> {
    if (!this.sessionId || generation !== this.generation || this.submittedItems.has(item.id)) return
    this.submittedItems.add(item.id)
    try {
      await api.appendTtsSessionChunk(this.sessionId, item.request)
    } catch (error) {
      this.submittedItems.delete(item.id)
      if (generation === this.generation) {
        this.reportError(error instanceof Error ? error : new Error(i18n.t('tts.appendChunkFailed', '提交 TTS 朗读分片失败')))
      }
    }
  }

  private openEvents(url: string, generation: number): EventSource {
    const source = new EventSource(url)
    for (const type of ['chunk_end', 'tts_error', 'stopped']) {
      source.addEventListener(type, event => {
        if (generation !== this.generation) return
        let data: TtsStreamEvent
        try {
          data = JSON.parse((event as MessageEvent).data) as TtsStreamEvent
        } catch {
          this.reportError(new Error(i18n.t('tts.progressEventFormatInvalid', 'TTS 进度事件格式无效')))
          return
        }
        if (type === 'chunk_end' && data.chunkId) {
          this.readyItems.set(data.chunkId, {
            audioEndMs: data.audioEndMs ?? null,
            durationMs: data.durationMs ?? null,
          })
          this.drainPlayback()
        } else if (type === 'tts_error') {
          const msg = data.message || i18n.t('tts.synthFailed', 'TTS 音频流合成失败')
          if (msg.startsWith(UNSUPPORTED_STREAM_FORMAT_PREFIX)) {
            this.fallbackCurrentItemToBlobMode()
            return
          }
          this.recoverOrReport(new Error(msg))
        } else if (type === 'stopped' && data.message !== 'stopped' && data.message !== 'removed') {
          if (this.isPaused) {
            this.markStreamDisconnectedWhilePaused()
            return
          }
          this.recoverOrReport(new Error(i18n.t('tts.streamStopped', 'TTS 音频流已停止')))
        }
      })
    }
    source.onerror = () => undefined
    return source
  }

  private fallbackCurrentItemToBlobMode() {
    const item = this.currentItem
    const settings = this.currentSettings
    const callback = item ? this.callbacks.get(item.id) : undefined
    if (!item || !settings || !callback) {
      this.reportError(new Error(i18n.t('tts.synthFailed', 'TTS 音频流合成失败')))
      return
    }
    this.blobModeSettingsKeys.add(this.getSettingsKey(settings))
    this.resetSession()
    this.speakInBlobMode(item.text, settings, callback.onEnd, callback.onError, 'replace', item.context)
  }

  private speakInBlobMode(
    cleanText: string,
    settings: ReaderSettings,
    onEnd: () => void,
    onError: (err: Error) => void,
    mode: TtsSpeakMode,
    context: TtsChunkContext,
  ) {
    if (!this.isBlobMode || mode === 'replace' || this.sessionSettingsKey !== this.getSettingsKey(settings)) {
      this.resetSession()
    }
    this.isBlobMode = true
    this.isPaused = false
    this.needsReconnectOnResume = false
    this.sessionSettingsKey = this.getSettingsKey(settings)

    const generation = ++this.generation
    const item = this.createItem(cleanText, settings, context)
    this.currentItemId = item.id
    this.currentItem = item
    this.currentSettings = settings
    this.lastError = null
    this.callbacks.set(item.id, { onEnd, onError })

    const audio = this.getAudio()
    const cacheKey = item.key
    const cachedPromise = this.blobPrefetchCache.get(cacheKey)
    this.blobPrefetchCache.delete(cacheKey)
    const blobTask = cachedPromise ?? this.fetchBlobForRequest(item.request)

    void blobTask
      .then(async blob => {
        if (generation !== this.generation || this.currentItemId !== item.id) return
        this.revokeActiveBlobUrl()
        const url = URL.createObjectURL(blob)
        this.activeBlobUrl = url
        audio.src = url
        audio.playbackRate = 1.0
        if (this.isPaused) return
        await audio.play().catch(err => {
          if (isPlayInterruptedError(err)) return
          this.reportError(err instanceof Error ? err : new Error(i18n.t('tts.cannotPlayAudioCheckNetwork', '无法播放音频，请检查网络或点击页面授予音频权限')))
        })
      })
      .catch(error => {
        if (generation === this.generation && this.currentItemId === item.id) {
          this.reportError(error instanceof Error ? error : new Error(i18n.t('tts.synthFailed', '语音合成失败')))
        }
      })
  }

  private fetchBlobForRequest(req: TtsSessionChunkRequest): Promise<Blob> {
    const controller = new AbortController()
    this.blobAbortController = controller
    return api.fetchTtsAudioBlob({
      text: req.text,
      voice: req.voice,
      rate: req.rate,
      pitch: req.pitch,
      engine: req.engine,
      httpTtsId: req.httpTtsId,
      customUrl: req.customUrl,
      customHeader: req.customHeader,
      customMethod: req.customMethod,
      customBody: req.customBody,
    }, controller.signal)
  }

  private finishCurrentBlobItem() {
    const currentId = this.currentItemId
    if (!currentId) return
    this.revokeActiveBlobUrl()
    const callback = this.callbacks.get(currentId)
    if (callback) {
      this.callbacks.delete(currentId)
      callback.onEnd()
    }
  }

  private revokeActiveBlobUrl() {
    if (this.activeBlobUrl) {
      URL.revokeObjectURL(this.activeBlobUrl)
      this.activeBlobUrl = null
    }
  }

  private reportError(error: Error) {
    if (isPlayInterruptedError(error)) return
    if (this.lastError?.message === error.message) return
    this.lastError = error
    const callback = this.currentItemId ? this.callbacks.get(this.currentItemId) : undefined
    callback?.onError(error)
  }

  private recoverOrReport(error: Error) {
    const item = this.currentItem
    if (item && this.currentSettings && this.recoveryAttempts < 1) {
      this.recoveryAttempts++
      const settings = this.currentSettings
      const callback = this.callbacks.get(item.id)
      this.resetSession()
      if (callback) this.callbacks.set(item.id, callback)
      const freshItem = this.createItem(item.text, settings, item.context)
      this.currentItemId = freshItem.id
      this.currentItem = freshItem
      this.currentSettings = settings
      this.pendingItems = [freshItem]
      this.startSession(settings)
      return
    }
    this.reportError(error)
  }

  private restartCurrentItem(latestSettings?: ReaderSettings) {
    const item = this.currentItem
    const settings = latestSettings ?? this.currentSettings
    const callback = item ? this.callbacks.get(item.id) : undefined
    this.resetSession()
    if (!item || !settings) return
    if (callback && this.blobModeSettingsKeys.has(this.getSettingsKey(settings))) {
      this.speakInBlobMode(item.text, settings, callback.onEnd, callback.onError, 'replace', item.context)
      return
    }
    const freshItem = this.createItem(item.text, settings, item.context)
    this.currentItemId = freshItem.id
    this.currentItem = freshItem
    this.currentSettings = settings
    if (callback) this.callbacks.set(freshItem.id, callback)
    this.pendingItems = [freshItem]
    this.recoveryAttempts = 0
    this.startSession(settings)
  }

  private drainPlayback() {
    if (!this.audio) return
    const nowMs = this.audio.currentTime * 1000
    const now = Date.now()

    if (!this.audio.paused && Number.isFinite(nowMs)) {
      if (Math.abs(nowMs - this.lastPlaybackCurrentTime) > 10) {
        this.lastPlaybackCurrentTime = nowMs
        this.lastPlaybackAdvanceAt = now
      }
    }

    const currentId = this.currentItemId
    if (!currentId) return

    const readyInfo = this.readyItems.get(currentId)
    if (!readyInfo) return

    if (this.currentItemAnchorMs === null && Number.isFinite(nowMs)) {
      this.currentItemAnchorMs = nowMs
    }

    const anchor = this.currentItemAnchorMs ?? nowMs
    const durationMs = readyInfo.durationMs
    const endMs = readyInfo.audioEndMs

    let isFinished = false

    if (durationMs != null && durationMs > 0 && Number.isFinite(nowMs)) {
      if (nowMs >= anchor + durationMs - 60) {
        isFinished = true
      } else if (
        nowMs >= anchor + durationMs - 600 &&
        this.lastPlaybackAdvanceAt > 0 &&
        now - this.lastPlaybackAdvanceAt > 350
      ) {
        isFinished = true
      }
    } else if (endMs != null && Number.isFinite(nowMs)) {
      if (nowMs + 180 >= endMs) {
        isFinished = true
      } else if (
        nowMs + 600 >= endMs &&
        this.lastPlaybackAdvanceAt > 0 &&
        now - this.lastPlaybackAdvanceAt > 350
      ) {
        isFinished = true
      }
    } else if (durationMs == null && endMs == null) {
      isFinished = true
    }

    if (isFinished) {
      this.readyItems.delete(currentId)
      this.completedItems.add(currentId)
      this.currentItemAnchorMs = Number.isFinite(nowMs) ? nowMs : null
      const callback = this.callbacks.get(currentId)
      if (callback) {
        this.callbacks.delete(currentId)
        callback.onEnd()
      }
    }
  }

  private resetSession() {
    const sessionId = this.sessionId
    this.isPaused = false
    this.needsReconnectOnResume = false
    this.isBlobMode = false
    this.stopPlaybackMonitor()
    this.generation++
    this.sessionAbortController?.abort()
    this.sessionAbortController = null
    this.blobAbortController?.abort()
    this.blobAbortController = null
    this.blobPrefetchCache.clear()
    this.revokeActiveBlobUrl()
    this.eventSource?.close()
    this.eventSource = null
    this.sessionId = null
    this.sessionSettingsKey = null
    this.sessionPromise = null
    this.submittedItems.clear()
    this.completedItems.clear()
    this.readyItems.clear()
    this.callbacks.clear()
    this.currentItemId = null
    this.currentItem = null
    this.currentSettings = null
    this.currentItemAnchorMs = null
    this.lastPlaybackCurrentTime = -1
    this.lastPlaybackAdvanceAt = 0
    this.lastError = null
    this.pendingItems = []
    if (this.audio) {
      this.audio.pause()
      this.audio.removeAttribute('src')
      this.audio.load()
    }
    if (sessionId) {
      void api.controlTtsSession(sessionId, 'stop').catch(() => undefined)
    }
  }
}

type StreamItem = {
  id: string
  text: string
  context: TtsChunkContext
  key: string
  request: TtsSessionChunkRequest
}

type TtsStreamEvent = {
  type: string
  sessionId: string
  chunkId?: string
  audioEndMs?: number
  durationMs?: number
  message?: string
}
