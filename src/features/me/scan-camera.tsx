import { View } from 'react-native';
import type { ScanCameraProps } from './scan-camera.ios';

/** Non-mobile fallback. Android and iOS resolve their platform-specific scanner. */
export default function ScanCamera(_props: ScanCameraProps) {
  return <View />;
}
