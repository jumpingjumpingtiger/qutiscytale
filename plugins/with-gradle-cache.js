const { withGradleProperties } = require('expo/config-plugins');

/**
 * Persist Gradle build-cache / performance flags into the CNG-generated
 * android/gradle.properties on every `expo prebuild` (and thus every
 * `eas build`). Because /android is gitignored and regenerated, these settings
 * would otherwise be lost each build. The global GRADLE_USER_HOME
 * (~/.gradle/gradle.properties) mirrors these for local builds; this plugin
 * keeps them version-controlled and portable to CI.
 */
const PROPS = [
  // Reuse task outputs across builds — the main speedup for repeated builds.
  { type: 'property', key: 'org.gradle.caching', value: 'true' },
  { type: 'property', key: 'org.gradle.parallel', value: 'true' },
  { type: 'property', key: 'org.gradle.daemon', value: 'true' },
];

module.exports = function withGradleCache(config) {
  return withGradleProperties(config, (cfg) => {
    for (const prop of PROPS) {
      const idx = cfg.modResults.findIndex(
        (item) => item.type === 'property' && item.key === prop.key
      );
      if (idx >= 0) {
        cfg.modResults[idx] = prop;
      } else {
        cfg.modResults.push(prop);
      }
    }
    return cfg;
  });
};
