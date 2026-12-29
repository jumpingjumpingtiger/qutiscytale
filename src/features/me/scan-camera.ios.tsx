import { CameraView, useCameraPermissions } from 'expo-camera';
import { useEffect } from 'react';
import { ActivityIndicator, Linking, StyleSheet, Text, View } from 'react-native';

import { AppButton } from '@/components/ui';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';
import { traceMeScan } from '@/utils/scan-trace';

export type ScanCameraProps = {
  active: boolean;
  themeBackground: string;
  onData: (data: string) => void;
  onMountError: (message: string) => void;
};

export default function ScanCamera({ active, themeBackground, onData, onMountError }: ScanCameraProps) {
  const theme = useTheme();
  const [permission, requestPermission] = useCameraPermissions();

  useEffect(() => {
    traceMeScan('camera-permission-state', {
      loaded: permission != null,
      granted: permission?.granted ?? null,
      canAskAgain: permission?.canAskAgain ?? null,
    });
  }, [permission?.granted, permission?.canAskAgain]);

  if (!permission) {
    return (
      <View style={[styles.center, { backgroundColor: themeBackground }]}>
        <ActivityIndicator color={theme.tint} />
        <Text style={{ color: theme.textSecondary, marginTop: Spacing.three }}>
          Checking camera permission…
        </Text>
      </View>
    );
  }
  if (!permission.granted) {
    return (
      <View style={[styles.center, { backgroundColor: themeBackground }]}>
        <Text style={{ color: theme.text, marginBottom: Spacing.three }}>
          Camera permission is required to scan identity / group / file QR codes.
        </Text>
        {permission.canAskAgain ? (
          <AppButton
            title="Grant camera"
            onPress={() => {
              traceMeScan('permission-request-start');
              void requestPermission().then(
                (result) => traceMeScan('permission-request-result', { granted: result.granted }),
                (error) => traceMeScan('permission-request-error', { error: String(error) })
              );
            }}
          />
        ) : (
          <AppButton title="Open settings" onPress={() => void Linking.openSettings()} />
        )}
      </View>
    );
  }
  if (!active) return <View style={[styles.center, { backgroundColor: themeBackground }]} />;
  return (
    <CameraView
      style={StyleSheet.absoluteFill}
      facing="back"
      mute
      barcodeScannerSettings={{ barcodeTypes: ['qr'] }}
      onCameraReady={() => traceMeScan('camera-ready')}
      onLayout={(event) => {
        const { width, height } = event.nativeEvent.layout;
        traceMeScan('camera-view-layout', { width, height });
      }}
      onBarcodeScanned={({ data }) => onData(data)}
      onMountError={({ message }) => {
        traceMeScan('camera-mount-error', { message });
        onMountError(message);
      }}
    />
  );
}

const styles = StyleSheet.create({
  center: { flex: 1, justifyContent: 'center', padding: Spacing.four },
});
