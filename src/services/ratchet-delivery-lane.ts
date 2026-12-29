/**
 * Serialize work belonging to one outbound ratchet chain. QUIC preserves
 * bytes within a stream; this also orders async JS producers before native.
 */
const laneTails = new Map<string, Promise<void>>();

export function p2pRatchetLaneKey(selfIdentityId: string, peerIdentityId: string): string {
  return `p2p:${selfIdentityId}:${peerIdentityId}`;
}

export function groupRatchetLaneKey(
  selfIdentityId: string,
  peerIdentityId: string,
  groupId: string
): string {
  return `group:${selfIdentityId}:${peerIdentityId}:${groupId}`;
}

export async function runRatchetDeliveryLane<T>(
  key: string,
  task: () => Promise<T>
): Promise<T> {
  const previous = laneTails.get(key) ?? Promise.resolve();
  const run = previous.catch(() => undefined).then(task);
  const tail = run.then(
    () => undefined,
    () => undefined
  );
  laneTails.set(key, tail);
  try {
    return await run;
  } finally {
    if (laneTails.get(key) === tail) laneTails.delete(key);
  }
}
