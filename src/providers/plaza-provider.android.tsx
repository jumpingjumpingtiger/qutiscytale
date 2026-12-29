import { createContext, use, useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { LanTransportNative } from 'lan-transport';
import { useApp } from '@/providers/app-provider';
import { type PlazaContextValue } from './plaza-provider-core';
import { plazaRepo } from '@/services/plazas';
import { validPlazaInfo } from '@/services/plaza-protocol';

const EMPTY_PLAZAS: PlazaContextValue['plazas'] = [];
const EMPTY_DISCOVERED: PlazaContextValue['discovered'] = [];
const EMPTY_MESSAGES: PlazaContextValue['messages'] = {};
const EMPTY_LIKES: PlazaContextValue['likes'] = {};
const EMPTY_HISTORY_VERSIONS: PlazaContextValue['historyVersions'] = {};

const PlazaActionsContext = createContext<PlazaContextValue | null>(null);

/**
 * Android Plaza runtime, directory, feed and read-target lifecycles are native.
 * This provider exposes only the two system-UI handoffs that still originate
 * in Expo routes: creating a Plaza and sending a picked attachment/message.
 */
export function PlazaProvider({ children }: { children: ReactNode }) {
  const { activeIdentity } = useApp();
  const owner = activeIdentity?.identityId ?? '';
  const [nativeSession, setNativeSession] = useState<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean } | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    setError(null);
    if (!owner || !LanTransportNative) {
      setNativeSession(null);
      return;
    }
    let live = true;
    const subscription = LanTransportNative.addListener('onPlazaSessionStateChanged', (state) => {
      if (live && state.ownerIdentityId === owner) setNativeSession(state);
    });
    void LanTransportNative.syncPlazasFromLocalState().then((state) => {
      if (live && state.ownerIdentityId === owner) setNativeSession(state);
    }).catch((cause: unknown) => {
      if (live) setError(cause instanceof Error ? cause.message : String(cause));
    });
    return () => { live = false; subscription.remove(); };
  }, [owner]);

  const join = useCallback<PlazaContextValue['join']>(async (info, nickname) => {
    if (!owner) throw new Error('Create or select an identity before joining a plaza.');
    if (!validPlazaInfo(info)) throw new Error('Invalid plaza.');
    const displayName = (nickname ?? activeIdentity?.nickname ?? 'Anonymous').trim().slice(0, 40);
    if (!displayName) throw new Error('Choose a nickname.');
    const committed = await plazaRepo.joinNative(owner, info, displayName);
    if (committed === null) throw new Error('Native Plaza service is unavailable. Update the app to continue.');
  }, [activeIdentity?.nickname, owner]);

  const send = useCallback<PlazaContextValue['send']>(async (plazaId, text, quote, asset) => {
    if (!owner) throw new Error('Active identity unavailable.');
    if (asset) {
      const messageId = await plazaRepo.sendAttachmentNative(owner, plazaId, text, quote, asset);
      if (!messageId) throw new Error('Native Plaza attachment sender is unavailable. Update the app to continue.');
      return;
    }
    const messageId = await plazaRepo.sendMessageNative(owner, plazaId, text, quote, undefined, null);
    if (!messageId) throw new Error('Native Plaza sender is unavailable. Update the app to continue.');
  }, [owner]);

  const setEnabled = useCallback<PlazaContextValue['setEnabled']>(async (enabled) => {
    if (!LanTransportNative) {
      throw new Error('Native Plaza controls are unavailable. Update the app to continue.');
    }
    try {
      const state = await LanTransportNative.setPlazaUdpEnabled(enabled);
      setNativeSession(state);
      setError(null);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
      throw cause;
    }
  }, []);

  const value = useMemo<PlazaContextValue>(() => ({
    plazas: EMPTY_PLAZAS,
    discovered: EMPTY_DISCOVERED,
    messages: EMPTY_MESSAGES,
    likes: EMPTY_LIKES,
    historyVersions: EMPTY_HISTORY_VERSIONS,
    online: nativeSession?.ownerIdentityId === owner && nativeSession.enabled && nativeSession.configured,
    enabled: nativeSession?.ownerIdentityId === owner && nativeSession.enabled || false,
    error,
    setEnabled,
    join,
    leave: async (plazaId) => {
      if (!owner || await plazaRepo.leaveNative(owner, plazaId) === null) {
        throw new Error('Native Plaza service is unavailable. Update the app to continue.');
      }
    },
    clear: async (plazaId) => {
      if (!owner) {
        throw new Error('Native Plaza history service is unavailable. Update the app to continue.');
      }
      await plazaRepo.clear(null, owner, plazaId);
    },
    loadRoom: async () => null,
    reading: () => {
      // NativePlazaPageView owns the Android feed's attached read target.
    },
    send,
    like: async (plazaId, targetMessageId) => {
      if (!owner) throw new Error('Active identity unavailable.');
      const result = await plazaRepo.sendLikeFromLocalState(owner, plazaId, targetMessageId);
      if (result === null) throw new Error('Native Plaza reactions are unavailable. Update the app to continue.');
      return result;
    },
  }), [error, join, nativeSession, owner, send, setEnabled]);

  return <PlazaActionsContext.Provider value={value}>{children}</PlazaActionsContext.Provider>;
}

export function usePlazas() {
  const context = use(PlazaActionsContext);
  if (!context) throw new Error('PlazaProvider missing');
  return context;
}

