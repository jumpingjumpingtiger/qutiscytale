const { withAndroidStyles } = require('expo/config-plugins');

// RN Pressable buttons opt out directly. Cover theme-provided feedback as well,
// including app-owned native dialog buttons and toolbar touch targets. This does
// not change external system pickers or permission dialogs owned by Android.
function disableThemeRipple(styles) {
  const theme = styles.resources.style?.find((style) => style.$?.name === 'AppTheme');
  if (!theme) throw new Error('Cannot disable touch ripple: AppTheme is missing');
  theme.item ??= [];
  for (const name of ['colorControlHighlight', 'android:colorControlHighlight']) {
    const existing = theme.item.find((item) => item.$?.name === name);
    if (existing) existing._ = '@android:color/transparent';
    else theme.item.push({ $: { name }, _: '@android:color/transparent' });
  }
  return styles;
}

module.exports = function withAndroidNoRipple(config) {
  return withAndroidStyles(config, (config) => {
    config.modResults = disableThemeRipple(config.modResults);
    return config;
  });
};

module.exports.disableThemeRipple = disableThemeRipple;
