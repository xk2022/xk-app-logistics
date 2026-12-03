import { ApiError } from './api'

export const driver005PhotoLimits = Object.freeze({ maxBytes: 5 * 1024 * 1024, maxSide: 4096, maxPerStage: 5 })
export type Driver005MediaType = 'image/jpeg' | 'image/png'
export interface PreparedDriver005Photo {
  readonly mediaType: Driver005MediaType
  readonly byteSize: number
  readonly width: number
  readonly height: number
  readonly sha256: string
  readonly __preparedDriver005Photo: unique symbol
}
type PrivatePhoto = { bytes: Uint8Array<ArrayBuffer>; mediaType: Driver005MediaType }
const prepared = new WeakMap<PreparedDriver005Photo, PrivatePhoto>()

function invalid(message: string): never { throw new ApiError(400, message) }
function active(signal?: AbortSignal) {
  if (signal?.aborted) throw new ApiError(0, '照片準備已中止，請重新選取。')
}
function dimensions(width: number, height: number) {
  if (!Number.isInteger(width) || !Number.isInteger(height) || width < 1 || height < 1 ||
    width > driver005PhotoLimits.maxSide || height > driver005PhotoLimits.maxSide) {
    invalid('照片寬、高各不得超過 4096 像素。')
  }
  return { width, height }
}

/** Local UX check only. The server independently verifies every original byte. */
export function inspectDriver005Image(bytes: Uint8Array<ArrayBuffer>): { mediaType: Driver005MediaType; width: number; height: number } {
  if (!bytes.length || bytes.length > driver005PhotoLimits.maxBytes) invalid('每張照片最多 5 MiB。')
  if (bytes.length >= 33 && [137, 80, 78, 71, 13, 10, 26, 10].every((v, i) => bytes[i] === v)) {
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
    if (view.getUint32(8) !== 13 || String.fromCharCode(...bytes.subarray(12, 16)) !== 'IHDR') invalid('PNG 照片內容無法辨識。')
    return { mediaType: 'image/png', ...dimensions(view.getUint32(16), view.getUint32(20)) }
  }
  if (bytes.length >= 4 && bytes[0] === 255 && bytes[1] === 216 && bytes.at(-2) === 255 && bytes.at(-1) === 217) {
    const frames = new Set([192, 193, 194, 195, 197, 198, 199, 201, 202, 203, 205, 206, 207])
    let offset = 2
    while (offset < bytes.length - 2) {
      if (bytes[offset] !== 255) invalid('JPEG 照片內容無法辨識。')
      while (bytes[offset] === 255) offset++
      const marker = bytes[offset++]
      if (marker === undefined || marker === 218 || marker === 217) break
      if (marker === 1 || marker >= 208 && marker <= 215) continue
      if (offset + 2 > bytes.length) break
      const length = bytes[offset] * 256 + bytes[offset + 1]
      if (length < 2 || offset + length > bytes.length) break
      if (frames.has(marker)) {
        if (length < 8) break
        return { mediaType: 'image/jpeg', ...dimensions(bytes[offset + 5] * 256 + bytes[offset + 6], bytes[offset + 3] * 256 + bytes[offset + 4]) }
      }
      offset += length
    }
  }
  invalid('請選擇內容完整的 JPEG 或 PNG 照片。')
}

async function decode(blob: Blob, signal?: AbortSignal): Promise<{ width: number; height: number }> {
  active(signal)
  if (typeof createImageBitmap === 'function') {
    let image: ImageBitmap
    try { image = await createImageBitmap(blob, { imageOrientation: 'none' }) }
    catch { invalid('瀏覽器無法讀取這張照片，請重新選取。') }
    try { active(signal); return dimensions(image.width, image.height) }
    finally { image.close() }
  }
  const url = URL.createObjectURL(blob)
  try {
    return await new Promise((resolve, reject) => {
      const image = new Image()
      const finish = () => { signal?.removeEventListener('abort', abort); image.onload = null; image.onerror = null; image.src = '' }
      const abort = () => { finish(); reject(new ApiError(0, '照片準備已中止，請重新選取。')) }
      signal?.addEventListener('abort', abort, { once: true })
      image.onload = () => { try { active(signal); const value = dimensions(image.naturalWidth, image.naturalHeight); finish(); resolve(value) } catch (error) { finish(); reject(error) } }
      image.onerror = () => { finish(); reject(new ApiError(400, '瀏覽器無法讀取這張照片，請重新選取。')) }
      image.src = url
      if (signal?.aborted) abort()
    })
  } finally { URL.revokeObjectURL(url) }
}

export async function hashDriver005Bytes(bytes: Uint8Array<ArrayBuffer>): Promise<string> {
  return [...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))].map((value) => value.toString(16).padStart(2, '0')).join('')
}

export async function prepareDriver005Photo(file: Blob, signal?: AbortSignal): Promise<PreparedDriver005Photo> {
  active(signal)
  if (file.size < 1 || file.size > driver005PhotoLimits.maxBytes) invalid('每張照片最多 5 MiB。')
  const bytes = new Uint8Array(await file.arrayBuffer())
  active(signal)
  if (bytes.length !== file.size) invalid('照片長度無法確認，請重新選取。')
  const details = inspectDriver005Image(bytes)
  if (file.type && file.type.toLowerCase() !== details.mediaType) invalid('照片格式與內容不一致。')
  const decoded = await decode(new Blob([bytes], { type: details.mediaType }), signal)
  active(signal)
  if (!(decoded.width === details.width && decoded.height === details.height) &&
    !(details.mediaType === 'image/jpeg' && decoded.width === details.height && decoded.height === details.width)) {
    invalid('照片尺寸與實際內容不一致。')
  }
  const sha256 = await hashDriver005Bytes(bytes)
  active(signal)
  const photo = Object.freeze({ ...details, byteSize: bytes.length, sha256 }) as PreparedDriver005Photo
  prepared.set(photo, { bytes, mediaType: details.mediaType })
  return photo
}

/** Returns a defensive copy; command intents retain their own original bytes. */
export function driver005PhotoBytes(photo: PreparedDriver005Photo): Uint8Array<ArrayBuffer> {
  const value = prepared.get(photo)
  if (!value) invalid('原照片已清除，請重新選取。')
  return new Uint8Array(value.bytes)
}
export function forgetDriver005Photo(photo: PreparedDriver005Photo): void { prepared.delete(photo) }
