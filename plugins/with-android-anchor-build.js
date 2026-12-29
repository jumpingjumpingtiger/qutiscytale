const { withAppBuildGradle } = require('expo/config-plugins');

module.exports = function withAndroidAnchorBuild(config) {
  return withAppBuildGradle(config, (mod) => {
    if (mod.modResults.language !== 'groovy') throw new Error('Expected Groovy app build.gradle');
    const marker = '// Rotate the JS anchor input immediately before each release Metro bundle.';
    if (!mod.modResults.contents.includes(marker)) {
      mod.modResults.contents += `
${marker}
tasks.configureEach { task ->
    if (task.name.startsWith("createBundle") && task.name.endsWith("JsAndAssets")) {
        task.outputs.upToDateWhen { false }
        task.doFirst {
            providers.exec {
                workingDir rootDir.parentFile
                commandLine "node", "scripts/generate-anchor-build.cjs"
            }.result.get().assertNormalExitValue()
        }
    }
}
`;
    }
    return mod;
  });
};
