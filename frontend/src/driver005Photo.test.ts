import { Blob as NodeBlob } from 'node:buffer'
import { webcrypto } from 'node:crypto'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { driver005PngHeader } from './driver005TestData'
import { driver005PhotoBytes, driver005PhotoLimits, forgetDriver005Photo, inspectDriver005Image, prepareDriver005Photo } from './driver005Photo'

beforeEach(() => { vi.stubGlobal('crypto', webcrypto); vi.stubGlobal('Blob', NodeBlob); vi.stubGlobal('createImageBitmap', vi.fn().mockResolvedValue({ width: 1, height: 1, close: vi.fn() })) })
describe('005 local photo prechecks keep original bytes and independent server authority', () => {
  it('keeps exact inclusive5MiB bytes, computes actualSHA, and defensively copies its private capability', async () => {
    const bytes = driver005PngHeader(1, 1, driver005PhotoLimits.maxBytes)
    const photo = await prepareDriver005Photo(new Blob([bytes], { type: 'image/png' }))
    expect(photo.byteSize).toBe(5242880)
    const expected = Buffer.from(await webcrypto.subtle.digest('SHA-256', bytes)).toString('hex')
    expect(photo.sha256 === expected).toBe(true)
    const copy = driver005PhotoBytes(photo); copy[0] = 0
    expect(driver005PhotoBytes(photo)[0]).toBe(137)
    forgetDriver005Photo(photo)
    expect(() => driver005PhotoBytes(photo)).toThrow('原照片已清除')
  })
  it('rejects oversize actual input before browser decoding', async () => {
    await expect(prepareDriver005Photo(new Blob([new Uint8Array(5242881)], { type: 'image/png' }))).rejects.toMatchObject({ status: 400 })
    expect(vi.mocked(createImageBitmap).mock.calls.length === 0).toBe(true)
  })
  it.each([[4096, 4096, true], [4097, 1, false], [1, 4097, false], [0, 1, false], [1, 0, false]])('uses per-side dimensions %i×%i rather than a4096-total-pixel cap', (width, height, allowed) => {
    const inspect = () => inspectDriver005Image(driver005PngHeader(width as number, height as number))
    if (allowed) expect(inspect()).toMatchObject({ width, height })
    else expect(inspect).toThrow()
  })
  it('detects JPEG header dimensions and rejects incorrect claimedMIME', async () => {
    const jpeg = Uint8Array.from([255, 216, 255, 192, 0, 11, 8, 0, 1, 0, 1, 1, 1, 17, 0, 255, 217])
    expect(inspectDriver005Image(jpeg)).toEqual({ mediaType: 'image/jpeg', width: 1, height: 1 })
    await expect(prepareDriver005Photo(new Blob([jpeg], { type: 'image/png' }))).rejects.toMatchObject({ status: 400 })
    expect(vi.mocked(createImageBitmap).mock.calls.length === 0).toBe(true)
  })
  it('requires actual browser decoding in addition to local signature checks', async () => {
    vi.mocked(createImageBitmap).mockRejectedValueOnce(new Error('synthetic invalid image'))
    await expect(prepareDriver005Photo(new Blob([driver005PngHeader()], { type: 'image/png' }))).rejects.toMatchObject({ status: 400 })
  })
  it('disposes a decoded image and refuses an aborted async result', async () => {
    const controller = new AbortController(), close = vi.fn()
    vi.mocked(createImageBitmap).mockImplementationOnce(async () => { controller.abort(); return { width: 1, height: 1, close } as unknown as ImageBitmap })
    await expect(prepareDriver005Photo(new Blob([driver005PngHeader()]), controller.signal)).rejects.toMatchObject({ status: 0 })
    expect(close).toHaveBeenCalledOnce()
  })
})
