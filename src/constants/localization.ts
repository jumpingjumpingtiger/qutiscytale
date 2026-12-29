import { EXTRA_COPY, EXTRA_LANGUAGES, type ExtraLanguage } from './localization-extra';

export type AppLanguage = 'zh-Hans' | 'zh-Hant' | 'en' | ExtraLanguage;

export const APP_LANGUAGES: { id: AppLanguage; label: string; nativeName: string }[] = [
  { id: 'zh-Hans', label: '简体中文', nativeName: '简体中文' },
  { id: 'zh-Hant', label: '繁體中文', nativeName: '繁體中文' },
  { id: 'en', label: 'English', nativeName: 'English' },
  ...EXTRA_LANGUAGES,
];

export function isAppLanguage(value: unknown): value is AppLanguage {
  return typeof value === 'string' && APP_LANGUAGES.some((language) => language.id === value);
}

const en = {
  'tabs.chats': 'Chats', 'tabs.discover': 'Discover', 'tabs.contacts': 'Contacts', 'tabs.groups': 'Groups', 'tabs.me': 'Me',
  'settings.title': 'Settings', 'settings.appearanceSection': 'Appearance', 'settings.language': 'Language', 'settings.languageSubtitle': 'Choose the app display language',
  'settings.appVersion': 'App version {{version}}', 'settings.codeVersion': 'Code version {{version}}',
  'settings.theme': 'Theme', 'settings.themeSubtitle': 'Choose colors for the app',
  'settings.deviceSection': 'Device', 'settings.installDetails': 'Install details',
  'settings.installDetailsSubtitle': 'View installation and device information',
  'settings.current': 'Current',
  'theme.mono': 'Monochrome · Dark', 'theme.emerald': 'Terminal Green · Dark',
  'theme.title': 'Theme', 'theme.frost': 'Frost Jade', 'theme.frostDescription': 'Cool mist backgrounds with a calm jade accent.',
  'theme.warm': 'Warm Paper', 'theme.warmDescription': 'Soft warm neutrals with a pine green accent.',
  'theme.mist': 'Blue Mist', 'theme.mistDescription': 'Blue gray surfaces with a clear deep teal accent.',
  'theme.blue': 'Messenger Blue', 'theme.blueDescription': 'A clear blue accent on calm neutral surfaces.',
  'theme.day': 'Day · Telegram Blue', 'theme.dayDescription': 'A fixed light palette with cool blue accents and clear message surfaces.',
  'theme.night': 'Night · Telegram Dark', 'theme.nightDescription': 'A fixed dark palette with slate surfaces and soft blue accents.',
  'theme.glass': 'Glass · Pale Aqua', 'theme.glassDescription': 'Soft aqua glass surfaces with a clear teal accent.',
  'theme.pixelGlass': 'Pixel · Sage Glass', 'theme.pixelGlassDescription': 'Soft sage surfaces, muted green accents, and a quiet charcoal night mode.',
  'settings.accountSection': 'Account', 'settings.account': 'Account', 'settings.noAccount': 'No active account',
  'settings.switchAccounts': 'Switch accounts or create a new one. Chats, groups, and LAN presence follow the active account.',
  'settings.discoverySection': 'Discovery', 'settings.lanPresence': 'LAN presence', 'settings.autoDiscovery': 'Auto discovery', 'settings.autoDiscoveryHint': 'Start LAN discovery on cold start',
  'settings.locationBssid': 'Location / BSSID', 'settings.locationBssidHint': 'Find more peers on the same Wi‑Fi AP',
  'settings.discoveryWarning': 'Turning either off means you may not see (or be seen by) people who keep those modes on.',
  'settings.discoveryVisible': 'You are visible on the LAN and can exchange messages with online peers.',
  'settings.discoveryOff': 'Turn this on to appear on Discover and exchange messages over LAN.',
  'settings.discoveryRunning': 'Discovery Running', 'settings.discoveryStopped': 'Discovery Stopped', 'settings.about': 'About',
  'settings.aboutHint': 'Opens in your browser. Features overview, privacy, data deletion, and open-source notices.',
  'settings.aboutHome': 'About the app', 'settings.privacy': 'Privacy Policy', 'settings.deletion': 'Data Deletion', 'settings.openSource': 'Open Source Licenses',
  'language.title': 'Language', 'language.choose': 'Select a language',
  'settings.turnOffAutoTitle': 'Turn off auto discovery?',
  'settings.turnOffAutoBody': 'With auto discovery off, you will not automatically appear to peers who keep discovery on. You can still start discovery manually here or on the Discover tab.',
  'common.cancel': 'Cancel', 'common.turnOff': 'Turn off', 'settings.turnOffLocationTitle': 'Turn off location / BSSID matching?',
  'settings.turnOffLocationBody': 'You will stay in the gateway-only cohort and will not discover peers who keep Find more with BSSID on. LAN-bound groups may also fail BSSID checks.',
  'settings.locationNotEnabled': 'Location not enabled', 'settings.startFailed': 'Start failed', 'settings.stopFailed': 'Stop failed', 'common.unknownError': 'Unknown error',
  'settings.accountCount': '{{name}} · {{count}} on this device',
} as const;

const zhHans: Record<keyof typeof en, string> = {
  'tabs.chats': '聊天', 'tabs.discover': '发现', 'tabs.contacts': '联系人', 'tabs.groups': '群组', 'tabs.me': '我的',
  'settings.title': '设置', 'settings.appearanceSection': '外观', 'settings.language': '语言', 'settings.languageSubtitle': '选择应用显示语言',
  'settings.appVersion': '应用版本 {{version}}', 'settings.codeVersion': '代码版本 {{version}}',
  'settings.theme': '主题', 'settings.themeSubtitle': '选择应用配色',
  'settings.deviceSection': '设备', 'settings.installDetails': '安装信息',
  'settings.installDetailsSubtitle': '查看应用安装和设备信息',
  'settings.current': '当前',
  'theme.mono': '黑白机 · 深色', 'theme.emerald': '终端绿 · 深色',
  'theme.title': '主题', 'theme.frost': '雾蓝玉绿', 'theme.frostDescription': '冷调雾蓝背景搭配柔和玉绿色。',
  'theme.warm': '暖纸松绿', 'theme.warmDescription': '温和米灰背景搭配沉稳松绿色。',
  'theme.mist': '浅雾深青', 'theme.mistDescription': '浅蓝灰背景搭配清晰的深青色。',
  'theme.blue': '通讯蓝', 'theme.blueDescription': '柔和中性背景搭配清晰蓝色强调。',
  'theme.day': '日间 · Telegram 蓝', 'theme.dayDescription': '固定浅色配色，采用清爽蓝色强调与清晰的消息层次。',
  'theme.night': '夜间 · Telegram 暗色', 'theme.nightDescription': '固定深色配色，采用石板蓝灰背景与柔和蓝色强调。',
  'theme.glass': '玻璃 · 淡青', 'theme.glassDescription': '柔和的淡青玻璃色层次，搭配清晰的青色强调。',
  'theme.pixelGlass': 'Pixel · 鼠尾草玻璃', 'theme.pixelGlassDescription': '鼠尾草灰绿玻璃底色，搭配柔和绿调与沉静的炭灰夜间主题。',
  'settings.accountSection': '账户', 'settings.account': '账户', 'settings.noAccount': '暂无启用的账户',
  'settings.switchAccounts': '切换或创建账户。聊天、群组和局域网在线状态会跟随当前账户。',
  'settings.discoverySection': '发现', 'settings.lanPresence': '局域网在线状态', 'settings.autoDiscovery': '自动发现', 'settings.autoDiscoveryHint': '应用启动时开始局域网发现',
  'settings.locationBssid': '位置 / BSSID', 'settings.locationBssidHint': '发现更多连接到同一 Wi‑Fi 接入点的设备',
  'settings.discoveryWarning': '关闭任一选项后，可能无法发现或被开启相应模式的用户发现。',
  'settings.discoveryVisible': '你已在局域网中显示，可与在线用户交换消息。',
  'settings.discoveryOff': '开启后，你会显示在“发现”页面，并可通过局域网交换消息。',
  'settings.discoveryRunning': '发现已开启', 'settings.discoveryStopped': '发现已关闭', 'settings.about': '关于',
  'settings.aboutHint': '在浏览器中打开功能介绍、隐私、数据删除和开源声明。',
  'settings.aboutHome': '关于应用', 'settings.privacy': '隐私政策', 'settings.deletion': '删除数据', 'settings.openSource': '开源许可',
  'language.title': '语言', 'language.choose': '选择应用语言',
  'settings.turnOffAutoTitle': '关闭自动发现？',
  'settings.turnOffAutoBody': '关闭后，你不会自动显示给保持发现功能开启的用户。你仍可在此处或“发现”页面手动开启发现。',
  'common.cancel': '取消', 'common.turnOff': '关闭', 'settings.turnOffLocationTitle': '关闭位置 / BSSID 匹配？',
  'settings.turnOffLocationBody': '你将仅留在网关匹配范围，无法发现开启 BSSID 匹配的用户。局域网绑定群组也可能无法通过 BSSID 校验。',
  'settings.locationNotEnabled': '位置服务未开启', 'settings.startFailed': '开启失败', 'settings.stopFailed': '停止失败', 'common.unknownError': '未知错误',
  'settings.accountCount': '{{name}} · 此设备上共 {{count}} 个',
};

const zhHant: Record<keyof typeof en, string> = {
  'tabs.chats': '聊天', 'tabs.discover': '探索', 'tabs.contacts': '聯絡人', 'tabs.groups': '群組', 'tabs.me': '我的',
  'settings.title': '設定', 'settings.appearanceSection': '外觀', 'settings.language': '語言', 'settings.languageSubtitle': '選擇應用程式顯示語言',
  'settings.appVersion': '應用程式版本 {{version}}', 'settings.codeVersion': '程式版本 {{version}}',
  'settings.theme': '主題', 'settings.themeSubtitle': '選擇應用程式配色',
  'settings.deviceSection': '裝置', 'settings.installDetails': '安裝資訊',
  'settings.installDetailsSubtitle': '查看應用程式安裝與裝置資訊',
  'settings.current': '目前',
  'theme.mono': '黑白機 · 深色', 'theme.emerald': '終端綠 · 深色',
  'theme.title': '主題', 'theme.frost': '霧藍玉綠', 'theme.frostDescription': '冷調霧藍背景搭配柔和玉綠色。',
  'theme.warm': '暖紙松綠', 'theme.warmDescription': '溫和米灰背景搭配沉穩松綠色。',
  'theme.mist': '淺霧深青', 'theme.mistDescription': '淺藍灰背景搭配清晰的深青色。',
  'theme.blue': '通訊藍', 'theme.blueDescription': '柔和中性背景搭配清晰藍色強調。',
  'theme.day': '日間 · Telegram 藍', 'theme.dayDescription': '固定淺色配色，採用清爽藍色強調與清晰的訊息層次。',
  'theme.night': '夜間 · Telegram 深色', 'theme.nightDescription': '固定深色配色，採用石板藍灰背景與柔和藍色強調。',
  'theme.glass': '玻璃 · 淡青', 'theme.glassDescription': '柔和的淡青玻璃色層次，搭配清晰的青色強調。',
  'theme.pixelGlass': 'Pixel · 鼠尾草玻璃', 'theme.pixelGlassDescription': '鼠尾草灰綠玻璃底色，搭配柔和綠調與沉靜的炭灰夜間主題。',
  'settings.accountSection': '帳戶', 'settings.account': '帳戶', 'settings.noAccount': '目前沒有啟用的帳戶',
  'settings.switchAccounts': '切換或建立帳戶。聊天、群組和區域網路狀態會跟隨目前帳戶。',
  'settings.discoverySection': '探索', 'settings.lanPresence': '區域網路在線狀態', 'settings.autoDiscovery': '自動探索', 'settings.autoDiscoveryHint': '應用程式啟動時開始區域網路探索',
  'settings.locationBssid': '位置 / BSSID', 'settings.locationBssidHint': '探索更多連線至相同 Wi‑Fi 存取點的裝置',
  'settings.discoveryWarning': '關閉任一選項後，可能無法探索或被已開啟相應模式的使用者探索。',
  'settings.discoveryVisible': '你已在區域網路中顯示，可與線上使用者交換訊息。',
  'settings.discoveryOff': '開啟後，你會顯示在「探索」頁面，並可透過區域網路交換訊息。',
  'settings.discoveryRunning': '探索已啟用', 'settings.discoveryStopped': '探索已停止', 'settings.about': '關於',
  'settings.aboutHint': '在瀏覽器中開啟功能介紹、隱私、資料刪除和開源聲明。',
  'settings.aboutHome': '關於應用程式', 'settings.privacy': '隱私權政策', 'settings.deletion': '刪除資料', 'settings.openSource': '開源授權',
  'language.title': '語言', 'language.choose': '選擇應用程式語言',
  'settings.turnOffAutoTitle': '關閉自動探索？',
  'settings.turnOffAutoBody': '關閉後，你不會自動顯示給保持探索功能開啟的使用者。你仍可在此處或「探索」頁面手動啟用探索。',
  'common.cancel': '取消', 'common.turnOff': '關閉', 'settings.turnOffLocationTitle': '關閉位置 / BSSID 配對？',
  'settings.turnOffLocationBody': '你將只留在閘道配對範圍，無法探索啟用 BSSID 配對的使用者。區域網路綁定群組也可能無法通過 BSSID 驗證。',
  'settings.locationNotEnabled': '位置服務未啟用', 'settings.startFailed': '啟動失敗', 'settings.stopFailed': '停止失敗', 'common.unknownError': '未知錯誤',
  'settings.accountCount': '{{name}} · 此裝置共 {{count}} 個',
};

export const LOCALIZED_COPY: Record<AppLanguage, Record<keyof typeof en, string>> = {
  ...EXTRA_COPY,
  en,
  'zh-Hans': zhHans,
  'zh-Hant': zhHant,
};

export type LocalizationKey = keyof typeof en;

export function localizedCopy(language: AppLanguage, key: LocalizationKey, values?: Record<string, string | number>) {
  let copy: string = LOCALIZED_COPY[language][key] ?? en[key];
  for (const [name, value] of Object.entries(values ?? {})) copy = copy.replaceAll(`{{${name}}}`, String(value));
  return copy;
}
