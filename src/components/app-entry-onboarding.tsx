import { useEffect, useState } from 'react';
import {
  Linking,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import { MotionModal as Modal, MotionCard } from '@/components/motion-modal';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import * as WebBrowser from 'expo-web-browser';

import { AppButton } from '@/components/ui';
import { ABOUT_LINKS } from '@/constants/about-links';
import { Fonts, Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import {
  isEntryOnboardingDone,
  markEntryOnboardingDone,
  saveAutoDiscoverPref,
} from '@/services/app-entry-prefs';
import { applyFindMoreWithBssid, getBssidLocationState } from '@/services/find-more-bssid';

type Step = 'privacy' | 'location' | 'discover';

type Props = {
  visible: boolean;
  onFinished: (result: { autoDiscover: boolean }) => void;
};

export function AppEntryOnboarding({ visible, onFinished }: Props) {
  const theme = useTheme();
  const [step, setStep] = useState<Step>('privacy');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (visible) setStep('privacy');
  }, [visible]);

  async function openLink(url: string) {
    try {
      await WebBrowser.openBrowserAsync(url);
    } catch {
      void Linking.openURL(url);
    }
  }

  async function onPrivacyAck() {
    setStep('location');
  }

  async function onLocationChoice(agree: boolean) {
    setBusy(true);
    try {
      if (agree) {
        const current = await getBssidLocationState();
        if (!current.granted) {
          await getBssidLocationState(true);
        }
        const after = await getBssidLocationState();
        await applyFindMoreWithBssid(after.granted);
      } else {
        await applyFindMoreWithBssid(false);
      }
      setStep('discover');
    } finally {
      setBusy(false);
    }
  }

  async function onDiscoverChoice(autoDiscover: boolean) {
    setBusy(true);
    try {
      await saveAutoDiscoverPref(autoDiscover);
      await markEntryOnboardingDone();
      onFinished({ autoDiscover });
    } finally {
      setBusy(false);
    }
  }

  const home = ABOUT_LINKS.find((l) => l.id === 'home')!;
  const privacy = ABOUT_LINKS.find((l) => l.id === 'privacy')!;

  return (
    <Modal visible={visible} transparent animationType="fade" onRequestClose={() => {}}>
      <View style={styles.backdrop}>
        <MotionCard
          style={[
            styles.card,
            { backgroundColor: theme.backgroundElement, borderColor: theme.border },
          ]}>
          {step === 'privacy' ? (
            <>
              <Text style={[styles.eyebrow, { color: theme.tint }]}>1 / 3</Text>
              <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
                Privacy & data
              </Text>
              <Text style={[styles.body, { color: theme.textSecondary }]}>
                This app uses anonymous local accounts with no chat server. Messages, contacts, and
                keys stay on your device. Android may show a Google Mobile Ads banner; see the app
                overview and Privacy Policy for details.
              </Text>
              <Pressable onPress={() => void openLink(home.url)}>
                <Text style={[styles.link, { color: theme.tint }]}>App features & overview</Text>
              </Pressable>
              <Pressable onPress={() => void openLink(privacy.url)}>
                <Text style={[styles.link, { color: theme.tint }]}>Privacy Policy</Text>
              </Pressable>
              <AppButton title="I understand" onPress={() => void onPrivacyAck()} disabled={busy} />
            </>
          ) : null}

          {step === 'location' ? (
            <>
              <Text style={[styles.eyebrow, { color: theme.tint }]}>2 / 3</Text>
              <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
                Location for Wi‑Fi discovery
              </Text>
              <Text style={[styles.body, { color: theme.textSecondary }]}>
                Location permission is used only to read Wi‑Fi SSID / BSSID so peers on the same
                access point (and LAN-bound groups) can match networks. It is not stored as a
                location history and is not used for GPS tracking. You can change this later in
                Settings or on Discover.
              </Text>
              <AppButton
                title="Agree"
                onPress={() => void onLocationChoice(true)}
                disabled={busy}
              />
              <AppButton
                title="Disagree"
                variant="secondary"
                onPress={() => void onLocationChoice(false)}
                disabled={busy}
              />
            </>
          ) : null}

          {step === 'discover' ? (
            <>
              <Text style={[styles.eyebrow, { color: theme.tint }]}>3 / 3</Text>
              <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
                Auto discovery
              </Text>
              <Text style={[styles.body, { color: theme.textSecondary }]}>
                Turn on auto discovery to start LAN presence whenever you cold-start the app. You
                can also start discovery manually on the Discover tab anytime.
              </Text>
              <AppButton
                title="Enable discovery"
                onPress={() => void onDiscoverChoice(true)}
                disabled={busy}
              />
              <AppButton
                title="Start manually"
                variant="secondary"
                onPress={() => void onDiscoverChoice(false)}
                disabled={busy}
              />
            </>
          ) : null}
        </MotionCard>
      </View>
    </Modal>
  );
}

/** Gate that loads whether first-run cards should show. */
export function useNeedsEntryOnboarding(ready: boolean, hasIdentity: boolean) {
  const [needs, setNeeds] = useState(false);
  const [checked, setChecked] = useState(false);

  useEffect(() => {
    if (!ready || !hasIdentity) {
      setNeeds(false);
      setChecked(false);
      return;
    }
    let cancelled = false;
    void isEntryOnboardingDone().then((done) => {
      if (!cancelled) {
        setNeeds(!done);
        setChecked(true);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [ready, hasIdentity]);

  return { needsOnboarding: needs, onboardingChecked: checked, setNeedsOnboarding: setNeeds };
}

const styles = StyleSheet.create({
  backdrop: {
    flex: 1,
    backgroundColor: 'rgba(15, 23, 42, 0.55)',
    justifyContent: 'center',
    padding: Spacing.four,
  },
  card: {
    borderRadius: 20,
    borderWidth: StyleSheet.hairlineWidth,
    padding: Spacing.four,
    gap: Spacing.three,
  },
  eyebrow: {
    fontSize: 12,
    fontWeight: '700',
    letterSpacing: 0.4,
  },
  title: {
    fontSize: 22,
    fontWeight: '800',
  },
  body: {
    fontSize: 15,
    lineHeight: 22,
  },
  link: {
    fontSize: 15,
    fontWeight: '600',
    textDecorationLine: 'underline',
  },
});
