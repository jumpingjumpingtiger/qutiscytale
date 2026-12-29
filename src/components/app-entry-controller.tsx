import { AppAlert as Alert } from '@/components/app-alert';
import {useCallback, useEffect, useRef, useState } from 'react';
import {} from 'react-native';

import { AppEntryOnboarding, useNeedsEntryOnboarding } from '@/components/app-entry-onboarding';
import {
  consumeColdStart,
  loadAutoDiscoverPref,
} from '@/services/app-entry-prefs';

type Props = {
  ready: boolean;
  hasIdentity: boolean;
  lanPresenceActive: boolean;
  startLanPresence: () => Promise<void>;
};

/**
 * agent.21 entry flow:
 * (1) First run → three cards
 * (2) Later cold starts → if discovery off, ask to enable (hot start: no prompt)
 */
export function AppEntryController({
  ready,
  hasIdentity,
  lanPresenceActive,
  startLanPresence,
}: Props) {
  const { needsOnboarding, onboardingChecked, setNeedsOnboarding } = useNeedsEntryOnboarding(
    ready,
    hasIdentity
  );
  const [showOnboarding, setShowOnboarding] = useState(false);
  const coldHandledRef = useRef(false);
  const lanPresenceActiveRef = useRef(lanPresenceActive);

  useEffect(() => {
    lanPresenceActiveRef.current = lanPresenceActive;
  }, [lanPresenceActive]);

  useEffect(() => {
    if (!onboardingChecked) return;
    if (needsOnboarding) {
      setShowOnboarding(true);
      return;
    }
    if (coldHandledRef.current) return;
    coldHandledRef.current = true;
    const isCold = consumeColdStart();
    if (!isCold) return;

    void (async () => {
      const auto = await loadAutoDiscoverPref();
      if (auto) {
        if (!lanPresenceActiveRef.current) {
          await startLanPresence();
        }
        return;
      }
      if (lanPresenceActiveRef.current) return;

      Alert.alert(
        'Start discovery?',
        'LAN discovery is off. Turn it on to find nearby peers and groups on this Wi‑Fi?',
        [
          { text: 'Not now', style: 'cancel' },
          {
            text: 'Turn on',
            onPress: () => {
              void startLanPresence();
            },
          },
        ]
      );
    })();
  }, [needsOnboarding, onboardingChecked, startLanPresence]);

  const onFinished = useCallback(
    (result: { autoDiscover: boolean }) => {
      setShowOnboarding(false);
      setNeedsOnboarding(false);
      coldHandledRef.current = true;
      consumeColdStart();
      if (result.autoDiscover) {
        void startLanPresence();
      }
    },
    [setNeedsOnboarding, startLanPresence]
  );

  return (
    <AppEntryOnboarding visible={showOnboarding && needsOnboarding} onFinished={onFinished} />
  );
}
