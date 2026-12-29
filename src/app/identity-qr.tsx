import { ScrollView, StyleSheet, Text, View } from 'react-native';
import QRCode from 'react-native-qrcode-svg';

import { QrCodeIcon } from '@/components/qr-icons';
import { avatarSource, DEFAULT_AVATAR_ID } from '@/constants/avatars';
import { Fonts, Spacing } from '@/constants/theme';
import { useBottomSafePadding } from '@/hooks/use-bottom-safe-padding';
import { useTheme } from '@/hooks/use-theme';
import { useApp } from '@/providers/app-provider';
import { useLocalSearchParams } from 'expo-router';

const QR_SIZE = 220;
const LOGO_SIZE = 52;

export default function IdentityQrScreen() {
  const theme = useTheme();
  const { activeIdentity, contacts, discoveredPeers } = useApp();
  const { identityId: rawIdentityId } = useLocalSearchParams<{ identityId?: string }>();
  const identityId = typeof rawIdentityId === 'string' ? rawIdentityId : activeIdentity?.identityId;
  const identity = identityId === activeIdentity?.identityId ? activeIdentity :
    contacts.find((contact) => contact.identityId === identityId) ?? discoveredPeers.find((peer) => peer.identityId === identityId);
  const bottomInset = useBottomSafePadding(Spacing.four);
  if (!identity) {
    return (
      <View style={[styles.center, { backgroundColor: theme.background }]}>
        <Text style={{ color: theme.text }}>No active identity</Text>
      </View>
    );
  }

  const payload = JSON.stringify({
    kind: 'identity',
    identityId: identity.identityId,
    publicKey: identity.publicKey,
    encPublicKey: 'encPublicKey' in identity ? identity.encPublicKey : undefined,
    nickname: identity.nickname,
  });

  return (
    <ScrollView
      style={{ backgroundColor: theme.background }}
      contentInsetAdjustmentBehavior="automatic"
      contentContainerStyle={[styles.content, { paddingBottom: bottomInset }]}>
      <View style={styles.titleRow}>
        <QrCodeIcon size={22} color={theme.tint} />
        <Text style={[styles.title, { color: theme.text, fontFamily: Fonts.rounded }]}>
          {identity.nickname}
        </Text>
      </View>
      <View style={[styles.qrWrap, { backgroundColor: '#FFFFFF' }]}>
        <QRCode
          value={payload}
          size={QR_SIZE}
          ecl="H"
          logo={avatarSource('avatarId' in identity ? identity.avatarId ?? DEFAULT_AVATAR_ID : DEFAULT_AVATAR_ID)}
          logoSize={LOGO_SIZE}
          logoMargin={3}
          logoBorderRadius={LOGO_SIZE / 2}
          logoBackgroundColor="#FFFFFF"
        />
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  content: {
    padding: Spacing.four,
    alignItems: 'center',
    gap: Spacing.three,
  },
  center: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  title: {
    fontSize: 24,
    fontWeight: '700',
  },
  titleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  qrWrap: {
    padding: Spacing.three,
    borderRadius: 20,
  },
});
