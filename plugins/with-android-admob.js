const { withAndroidManifest } = require('@expo/config-plugins');

const ADMOB_APPLICATION_ID = 'com.google.android.gms.ads.APPLICATION_ID';

/** Add the Google Mobile Ads App ID without linking the React Native Ads bridge. */
module.exports = function withAndroidAdmob(config, { androidAppId }) {
  const appId = String(androidAppId ?? '').trim();
  if (!appId) return config;

  return withAndroidManifest(config, (mod) => {
    const application = mod.modResults.manifest.application?.[0];
    if (!application) throw new Error('Android manifest has no <application> element');

    const metadata = application['meta-data'] ?? (application['meta-data'] = []);
    const existing = metadata.find((item) => item.$?.['android:name'] === ADMOB_APPLICATION_ID);
    if (existing) {
      existing.$['android:value'] = appId;
    } else {
      metadata.push({
        $: {
          'android:name': ADMOB_APPLICATION_ID,
          'android:value': appId,
        },
      });
    }
    return mod;
  });
};
