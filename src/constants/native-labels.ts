import { type AppLanguage } from './localization';
import { NATIVE_UI_TERMS, NATIVE_UI_TRANSLATIONS } from './native-ui-translations';

export const NATIVE_LABEL_KEYS = ["searchChats", "searchContacts", "searchGroups", "scan", "newGroup", "noChats", "noGroups", "noContacts", "noMatches", "online", "offline", "settings", "all", "people", "bound", "open", "plaza", "discoveryOff", "discoveryEmpty", "send", "message", "attach", "cancel", "searching", "lanReady", "lanStub", "foregroundFirst"] as const;
export type NativeLabelKey = (typeof NATIVE_LABEL_KEYS)[number];

const labels: Record<AppLanguage, readonly string[]> = {
  "en": ["Search chat history", "Search contacts", "Search groups", "Scan", "New group", "No chats yet · Start a chat from Contacts or Groups", "No groups yet · Create one with +", "No contacts · Discover a peer or scan their QR", "No matches", "Online", "Offline", "Settings", "All", "People", "Bound", "Open", "Plaza", "Discovery is off · Start discovery to find nearby peers", "Nothing discovered yet · Stay on the same Wi-Fi", "Send", "Message", "Attach", "Cancel", "Searching on this device…", "LAN ready", "LAN stub", "Foreground first"],
  "zh-Hans": ["搜索聊天记录", "搜索联系人", "搜索群组", "扫描", "新建群组", "暂无聊天 · 从联系人或群组开始聊天", "暂无群组 · 点击 + 创建", "暂无联系人 · 发现用户或扫描二维码", "没有匹配结果", "在线", "离线", "设置", "全部", "人员", "绑定", "开放", "广场", "发现已关闭 · 开启发现以查找附近用户", "暂无发现 · 请保持连接同一 Wi-Fi", "发送", "消息", "附件", "取消", "正在此设备上搜索…", "局域网就绪", "局域网不可用", "需要前台运行"],
  "zh-Hant": ["搜尋聊天記錄", "搜尋聯絡人", "搜尋群組", "掃描", "新增群組", "尚無聊天 · 從聯絡人或群組開始聊天", "尚無群組 · 點擊 + 建立", "尚無聯絡人 · 探索使用者或掃描其 QR 碼", "沒有符合結果", "在線", "離線", "設定", "全部", "人員", "綁定", "開放", "廣場", "探索已關閉 · 開啟探索以尋找附近使用者", "尚無探索結果 · 請連線至同一 Wi-Fi", "傳送", "訊息", "附件", "取消", "正在此裝置上搜尋…", "區域網路就緒", "區域網路不可用", "需要前景執行"],
  "es": ["Buscar conversaciones", "Buscar contactos", "Buscar grupos", "Escanear", "Nuevo grupo", "Aún no hay chats · Inicia uno desde Contactos o Grupos", "No hay grupos · Crea uno con +", "Sin contactos · Descubre a alguien o escanea su QR", "Sin resultados", "En línea", "Sin conexión", "Ajustes", "Todos", "Personas", "Vinculados", "Abiertos", "Plaza", "Descubrimiento desactivado · Actívalo para encontrar usuarios cercanos", "Sin resultados aún · Conéctate al mismo Wi-Fi", "Enviar", "Mensaje", "Adjuntar", "Cancelar", "Buscando en este dispositivo…", "LAN lista", "LAN no disponible", "Requiere primer plano"],
  "fr": ["Rechercher des discussions", "Rechercher des contacts", "Rechercher des groupes", "Scanner", "Nouveau groupe", "Aucune discussion · Commencez depuis Contacts ou Groupes", "Aucun groupe · Créez-en un avec +", "Aucun contact · Découvrez quelqu’un ou scannez son QR", "Aucun résultat", "En ligne", "Hors ligne", "Paramètres", "Tous", "Personnes", "Liés", "Ouverts", "Place publique", "Découverte désactivée · Activez-la pour trouver des utilisateurs proches", "Aucun résultat · Restez sur le même Wi-Fi", "Envoyer", "Message", "Joindre", "Annuler", "Recherche sur cet appareil…", "LAN prêt", "LAN indisponible", "Premier plan requis"],
  "de": ["Chats suchen", "Kontakte suchen", "Gruppen suchen", "Scannen", "Neue Gruppe", "Noch keine Chats · Starte einen Chat über Kontakte oder Gruppen", "Keine Gruppen · Erstelle eine mit +", "Keine Kontakte · Entdecke jemanden oder scanne dessen QR-Code", "Keine Treffer", "Online", "Offline", "Einstellungen", "Alle", "Personen", "Gebunden", "Offen", "Platz", "Erkennung aus · Aktiviere sie, um Personen in der Nähe zu finden", "Noch keine Ergebnisse · Bleibe im selben WLAN", "Senden", "Nachricht", "Anhängen", "Abbrechen", "Suche auf diesem Gerät…", "LAN bereit", "LAN nicht verfügbar", "Vordergrund erforderlich"],
  "ja": ["チャットを検索", "連絡先を検索", "グループを検索", "スキャン", "新規グループ", "チャットはありません · 連絡先かグループから開始", "グループはありません · + で作成", "連絡先がありません · 検出するか QR をスキャン", "一致する結果なし", "オンライン", "オフライン", "設定", "すべて", "ユーザー", "バインド済み", "オープン", "広場", "検出はオフです · 近くのユーザーを検出してください", "検出結果なし · 同じ Wi-Fi に接続してください", "送信", "メッセージ", "添付", "キャンセル", "端末内を検索中…", "LAN 準備完了", "LAN 利用不可", "フォアグラウンドが必要"],
  "ko": ["채팅 검색", "연락처 검색", "그룹 검색", "스캔", "새 그룹", "아직 채팅이 없습니다 · 연락처 또는 그룹에서 시작하세요", "그룹 없음 · +로 만드세요", "연락처 없음 · 사용자를 찾거나 QR을 스캔하세요", "검색 결과 없음", "온라인", "오프라인", "설정", "전체", "사람", "연결됨", "공개", "광장", "검색 꺼짐 · 주변 사용자를 찾으려면 켜세요", "검색 결과 없음 · 같은 Wi-Fi에 연결하세요", "보내기", "메시지", "첨부", "취소", "이 기기에서 검색 중…", "LAN 준비됨", "LAN 사용 불가", "포그라운드 필요"],
  "pt": ["Pesquisar conversas", "Pesquisar contatos", "Pesquisar grupos", "Escanear", "Novo grupo", "Sem conversas · Inicie pelos Contatos ou Grupos", "Sem grupos · Crie um com +", "Sem contatos · Descubra alguém ou leia seu QR", "Nenhum resultado", "Online", "Offline", "Configurações", "Todos", "Pessoas", "Vinculados", "Abertos", "Praça", "Descoberta desativada · Ative para encontrar pessoas próximas", "Nada encontrado · Conecte-se ao mesmo Wi-Fi", "Enviar", "Mensagem", "Anexar", "Cancelar", "Pesquisando neste dispositivo…", "LAN pronta", "LAN indisponível", "Primeiro plano necessário"],
  "ru": ["Поиск чатов", "Поиск контактов", "Поиск групп", "Сканировать", "Новая группа", "Нет чатов · Начните через Контакты или Группы", "Нет групп · Создайте с помощью +", "Нет контактов · Найдите пользователя или сканируйте QR", "Нет совпадений", "В сети", "Не в сети", "Настройки", "Все", "Люди", "Связанные", "Открытые", "Площадь", "Поиск выключен · Включите поиск людей рядом", "Ничего не найдено · Подключитесь к тому же Wi-Fi", "Отправить", "Сообщение", "Прикрепить", "Отмена", "Поиск на устройстве…", "LAN готова", "LAN недоступна", "Нужен передний план"],
  "ar": ["البحث في الدردشات", "البحث في جهات الاتصال", "البحث في المجموعات", "مسح", "مجموعة جديدة", "لا توجد دردشات · ابدأ من جهات الاتصال أو المجموعات", "لا توجد مجموعات · أنشئ واحدة عبر +", "لا توجد جهات اتصال · اكتشف مستخدماً أو امسح رمزه", "لا توجد نتائج", "متصل", "غير متصل", "الإعدادات", "الكل", "الأشخاص", "مرتبط", "مفتوح", "الساحة", "الاكتشاف متوقف · فعّله للعثور على مستخدمين قريبين", "لا نتائج بعد · اتصل بشبكة Wi-Fi نفسها", "إرسال", "رسالة", "إرفاق", "إلغاء", "جارٍ البحث على الجهاز…", "الشبكة جاهزة", "الشبكة غير متاحة", "يلزم التشغيل في المقدمة"],
  "hi": ["चैट खोजें", "संपर्क खोजें", "समूह खोजें", "स्कैन", "नया समूह", "अभी कोई चैट नहीं · संपर्क या समूह से शुरू करें", "कोई समूह नहीं · + से बनाएँ", "कोई संपर्क नहीं · उपयोगकर्ता खोजें या QR स्कैन करें", "कोई परिणाम नहीं", "ऑनलाइन", "ऑफ़लाइन", "सेटिंग्स", "सभी", "लोग", "बद्ध", "खुले", "चौक", "खोज बंद है · आसपास के उपयोगकर्ता खोजने के लिए चालू करें", "अभी कुछ नहीं मिला · उसी Wi-Fi से जुड़ें", "भेजें", "संदेश", "संलग्न करें", "रद्द करें", "इस डिवाइस पर खोज जारी है…", "LAN तैयार", "LAN उपलब्ध नहीं", "फ़ोरग्राउंड आवश्यक"],
  "id": ["Cari obrolan", "Cari kontak", "Cari grup", "Pindai", "Grup baru", "Belum ada obrolan · Mulai dari Kontak atau Grup", "Belum ada grup · Buat dengan +", "Tidak ada kontak · Temukan pengguna atau pindai QR", "Tidak ada hasil", "Daring", "Luring", "Pengaturan", "Semua", "Orang", "Terikat", "Terbuka", "Alun-alun", "Penemuan mati · Aktifkan untuk mencari pengguna terdekat", "Belum ditemukan · Sambungkan ke Wi-Fi yang sama", "Kirim", "Pesan", "Lampirkan", "Batal", "Mencari di perangkat ini…", "LAN siap", "LAN tidak tersedia", "Perlu di latar depan"],
  "it": ["Cerca chat", "Cerca contatti", "Cerca gruppi", "Scansiona", "Nuovo gruppo", "Nessuna chat · Inizia da Contatti o Gruppi", "Nessun gruppo · Creane uno con +", "Nessun contatto · Trova qualcuno o scansiona il QR", "Nessun risultato", "Online", "Offline", "Impostazioni", "Tutti", "Persone", "Associati", "Aperti", "Piazza", "Scoperta disattivata · Attivala per trovare utenti vicini", "Nessun risultato · Connettiti allo stesso Wi-Fi", "Invia", "Messaggio", "Allega", "Annulla", "Ricerca sul dispositivo…", "LAN pronta", "LAN non disponibile", "Primo piano richiesto"],
  "tr": ["Sohbet ara", "Kişi ara", "Grup ara", "Tara", "Yeni grup", "Henüz sohbet yok · Kişiler veya Gruplar bölümünden başla", "Grup yok · + ile oluştur", "Kişi yok · Birini keşfet veya QR kodunu tara", "Sonuç yok", "Çevrimiçi", "Çevrimdışı", "Ayarlar", "Tümü", "Kişiler", "Bağlı", "Açık", "Meydan", "Keşif kapalı · Yakındaki kullanıcıları bulmak için aç", "Henüz sonuç yok · Aynı Wi-Fi ağına bağlan", "Gönder", "Mesaj", "Ekle", "İptal", "Bu cihazda aranıyor…", "LAN hazır", "LAN kullanılamıyor", "Ön planda olmalı"],
};

const discoveryScopes: Record<AppLanguage, readonly [string, string]> = {
  en: ['Others only', 'Everyone'],
  'zh-Hans': ['只看别人', '查看全部'],
  'zh-Hant': ['只看別人', '查看全部'],
  es: ['Solo otros', 'Todos'],
  fr: ['Autres uniquement', 'Tout le monde'],
  de: ['Nur andere', 'Alle'],
  ja: ['自分以外', 'すべて'],
  ko: ['다른 사람만', '모두'],
  pt: ['Somente outros', 'Todos'],
  ru: ['Только другие', 'Все'],
  ar: ['الآخرون فقط', 'الجميع'],
  hi: ['केवल अन्य', 'सभी'],
  id: ['Hanya lainnya', 'Semua'],
  it: ['Solo altri', 'Tutti'],
  tr: ['Yalnızca diğerleri', 'Herkes'],
};

// Wi-Fi disconnected, service idle, service starting.
const lanStates: Record<AppLanguage, readonly [string, string, string]> = {
  en: ['Wi-Fi disconnected', 'LAN service not started', 'Connecting LAN…'],
  'zh-Hans': ['未连接 Wi-Fi', '局域网服务未启动', '正在连接局域网…'],
  'zh-Hant': ['未連接 Wi-Fi', '區域網路服務未啟動', '正在連線至區域網路…'],
  es: ['Wi-Fi desconectado', 'Servicio LAN inactivo', 'Conectando a LAN…'],
  fr: ['Wi-Fi déconnecté', 'Service LAN arrêté', 'Connexion au LAN…'],
  de: ['WLAN getrennt', 'LAN-Dienst nicht gestartet', 'LAN-Verbindung wird hergestellt…'],
  ja: ['Wi-Fi 未接続', 'LAN サービス停止中', 'LAN に接続中…'],
  ko: ['Wi-Fi 연결 끊김', 'LAN 서비스 중지됨', 'LAN 연결 중…'],
  pt: ['Wi-Fi desconectado', 'Serviço LAN parado', 'Conectando à LAN…'],
  ru: ['Wi-Fi отключён', 'Служба LAN не запущена', 'Подключение к LAN…'],
  ar: ['Wi-Fi غير متصل', 'خدمة الشبكة متوقفة', 'جارٍ الاتصال بالشبكة…'],
  hi: ['Wi-Fi बंद है', 'LAN सेवा शुरू नहीं हुई', 'LAN से जुड़ रहा है…'],
  id: ['Wi-Fi terputus', 'Layanan LAN belum aktif', 'Menghubungkan ke LAN…'],
  it: ['Wi-Fi disconnesso', 'Servizio LAN non avviato', 'Connessione LAN…'],
  tr: ['Wi-Fi bağlı değil', 'LAN hizmeti başlatılmadı', 'LAN bağlantısı kuruluyor…'],
};

const yesterdayLabels: Record<AppLanguage, string> = {
  en: 'Yesterday', 'zh-Hans': '昨天', 'zh-Hant': '昨天',
  es: 'Ayer', fr: 'Hier', de: 'Gestern', ja: '昨日', ko: '어제',
  pt: 'Ontem', ru: 'Вчера', ar: 'أمس', hi: 'कल', id: 'Kemarin',
  it: 'Ieri', tr: 'Dün',
};

export function nativeLabels(language: AppLanguage): Record<NativeLabelKey, string> & Record<string, string> {
  return Object.fromEntries([
    ...NATIVE_LABEL_KEYS.map((key, index) => [key, labels[language][index]]),
    ...NATIVE_UI_TERMS.map((term, index) => [`ui.${term}`, NATIVE_UI_TRANSLATIONS[language][index]]),
    ['discoveryOthers', discoveryScopes[language][0]],
    ['discoveryEveryone', discoveryScopes[language][1]],
    ['languageTag', language],
    ['yesterday', yesterdayLabels[language]],
    ['ui.lanWifiMissing', lanStates[language][0]],
    ['ui.lanIdle', lanStates[language][1]],
    ['ui.lanStarting', lanStates[language][2]],
  ]) as Record<NativeLabelKey, string> & Record<string, string>;
}
