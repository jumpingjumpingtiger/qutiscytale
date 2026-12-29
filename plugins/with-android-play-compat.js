const {
  withAndroidManifest,
  withGradleProperties,
} = require('expo/config-plugins');

const OPTIONAL_HARDWARE_FEATURES = [
  'android.hardware.screen.portrait',
  'android.hardware.wifi',
];

function withOptionalHardwareFeatures(config) {
  return withAndroidManifest(config, (modConfig) => {
    const manifest = modConfig.modResults.manifest;
    const features = manifest['uses-feature'] ?? [];

    for (const name of OPTIONAL_HARDWARE_FEATURES) {
      const existing = features.find((feature) => feature.$?.['android:name'] === name);
      if (existing) {
        existing.$['android:required'] = 'false';
      } else {
        features.push({
          $: {
            'android:name': name,
            'android:required': 'false',
          },
        });
      }
    }

    manifest['uses-feature'] = features;
    return modConfig;
  });
}

function withReleaseMinification(config) {
  return withGradleProperties(config, (modConfig) => {
    const properties = modConfig.modResults;
    const key = 'android.enableMinifyInReleaseBuilds';
    const existing = properties.find(
      (property) => property.type === 'property' && property.key === key
    );

    if (existing) {
      existing.value = 'true';
    } else {
      properties.push({ type: 'property', key, value: 'true' });
    }

    return modConfig;
  });
}

module.exports = function withAndroidPlayCompat(config) {
  return withReleaseMinification(withOptionalHardwareFeatures(config));
};
