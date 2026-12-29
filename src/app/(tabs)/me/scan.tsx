/** Keep scans opened from Me inside the Me stack, like migration and file tools. */
import ScanScreen from '@/features/me/scan-screen';
import { traceMeScan } from '@/utils/scan-trace';
import { useEffect } from 'react';

export default function MeScanRoute() {
  useEffect(() => {
    traceMeScan('route-mounted');
    return () => traceMeScan('route-unmounted');
  }, []);
  return <ScanScreen />;
}
