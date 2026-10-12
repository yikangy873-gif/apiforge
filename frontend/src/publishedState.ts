import type { Endpoint } from './types'
import type { PublishedContract } from './publishedContract'
/** Published configuration is an independent snapshot, never a projection of the draft. */
export function publishedSnapshot(endpoint: Endpoint): PublishedContract | null {
  if (endpoint.published !== true || !endpoint.publishedContract) return null
  return JSON.parse(JSON.stringify(endpoint.publishedContract)) as PublishedContract
}
export function editorPrimaryAction(hasEndpoint: boolean, dirty: boolean, tested: boolean): 'save-test' | 'test' | 'publish' {
  if (!hasEndpoint || dirty) return 'save-test'
  return tested ? 'publish' : 'test'
}

export interface InvocationSnapshot {
  session: number
  revisionId: string
  method: 'GET' | 'POST'
  path: string
  payload: unknown
}

export function captureInvocation(session: number, contract: PublishedContract, path: string, payload: unknown): InvocationSnapshot {
  return { session, revisionId: contract.revisionId, method: contract.method, path, payload: JSON.parse(JSON.stringify(payload)) }
}

export function invocationIsCurrent(target: InvocationSnapshot, session: number, contract: PublishedContract | null): boolean {
  return target.session === session && contract !== null && target.revisionId === contract.revisionId
}

export async function confirmInvocation(
  target: InvocationSnapshot,
  confirmation: Promise<boolean>,
  current: () => { session: number; contract: PublishedContract | null },
): Promise<'confirmed' | 'cancelled' | 'changed'> {
  if (!await confirmation) return 'cancelled'
  const latest = current()
  return invocationIsCurrent(target, latest.session, latest.contract) ? 'confirmed' : 'changed'
}
