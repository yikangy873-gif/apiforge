import { expect, it } from 'vitest'
import { publishedSnapshot, editorPrimaryAction, captureInvocation, invocationIsCurrent, confirmInvocation } from './publishedState'
import type { Endpoint } from './types'
const publishedContract = { revisionId: 'online-r1', method: 'GET' as const, path: '/live', contentType: 'application/json', jsonExample: '{"online":1}', params: [{ name: 'online', sourceKey: 'online', type: 'integer' as const, required: true }] }
it('published request configuration never falls back to the current draft', () => {
  const endpoint = { published: true, method: 'POST', path: '/draft', jsonExample: '{"draft":2}', params: [], publishedContract } as unknown as Endpoint
  expect(publishedSnapshot(endpoint)).toEqual(publishedContract)
  expect(publishedSnapshot({ ...endpoint, publishedContract: null })).toBeNull()
  expect(publishedSnapshot({ ...endpoint, published: false })).toBeNull()
  const snapshot = publishedSnapshot(endpoint)!
  snapshot.params[0].name = 'mutated'
  expect(publishedContract.params[0].name).toBe('online')
})
it('the primary action follows new, edited, saved untested, and passed states', () => {
  expect(editorPrimaryAction(false, false, false)).toBe('save-test')
  expect(editorPrimaryAction(true, true, false)).toBe('save-test')
  expect(editorPrimaryAction(true, false, false)).toBe('test')
  expect(editorPrimaryAction(true, false, true)).toBe('publish')
})

it('confirmation binds payload, method, path and revision to the same publication', () => {
  const payload = { id: 1, options: { active: true } }
  const captured = captureInvocation(7, publishedContract, '/api/open/app/live', payload)
  payload.id = 99; payload.options.active = false
  expect(captured).toEqual({ session: 7, revisionId: 'online-r1', method: 'GET', path: '/api/open/app/live', payload: { id: 1, options: { active: true } } })
  expect(invocationIsCurrent(captured, 7, publishedContract)).toBe(true)
  expect(invocationIsCurrent(captured, 7, { ...publishedContract, revisionId: 'online-r2', method: 'POST', path: '/new' })).toBe(false)
  expect(invocationIsCurrent(captured, 8, publishedContract)).toBe(false)
  expect(invocationIsCurrent(captured, 7, null)).toBe(false)
})

it('cancels confirmation after the published revision changes without approving dispatch', async () => {
  let accept!: (confirmed: boolean) => void
  const confirmation = new Promise<boolean>(resolve => { accept = resolve })
  let currentContract = publishedContract
  const target = captureInvocation(7, currentContract, '/api/open/app/live', { id: 1 })
  const pending = confirmInvocation(target, confirmation, () => ({ session: 7, contract: currentContract }))
  currentContract = { ...publishedContract, revisionId: 'online-r2' }
  accept(true)
  expect(await pending).toBe('changed')
  expect(await confirmInvocation(target, Promise.resolve(false), () => ({ session: 7, contract: publishedContract }))).toBe('cancelled')
  expect(await confirmInvocation(target, Promise.resolve(true), () => ({ session: 8, contract: publishedContract }))).toBe('changed')
  expect(await confirmInvocation(target, Promise.resolve(true), () => ({ session: 7, contract: publishedContract }))).toBe('confirmed')
})
