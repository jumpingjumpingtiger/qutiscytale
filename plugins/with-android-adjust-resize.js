const { withAndroidManifest } = require('expo/config-plugins');

/**
 * Default MainActivity softInputMode = adjustResize (matches
 * expo.android.softwareKeyboardLayoutMode = "resize"; this plugin pins it so a
 * future prebuild cannot drift).
 *
 * The chat shell switches the window to ADJUST_NOTHING at runtime for the chat
 * visit (KeyboardController.setInputMode) and restores the default on unmount.
 * Non-chat screens (Account, onboarding) rely on adjustResize + KAV.
 */
function withAndroidAdjustResize(config) {
  return withAndroidManifest(config, (cfg) => {
    const app = cfg.modResults.manifest.application?.[0];
    if (app) {
      app.$['android:enableOnBackInvokedCallback'] = 'true';
    }
    const activities = app?.activity ?? [];
    for (const activity of activities) {
      const name = activity.$?.['android:name'] ?? '';
      if (!name.endsWith('.MainActivity') && name !== '.MainActivity') continue;
      activity.$['android:windowSoftInputMode'] = 'adjustResize';
    }
    return cfg;
  });
}

module.exports = withAndroidAdjustResize;
