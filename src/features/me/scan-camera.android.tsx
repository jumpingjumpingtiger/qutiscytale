import { View } from 'react-native';
import type { ScanCameraProps } from './scan-camera.ios';

/** Android scanning and permission lifecycle are owned by NativeQrScanner. */
export default function ScanCamera(_props: ScanCameraProps) {
  return <View />;
}
