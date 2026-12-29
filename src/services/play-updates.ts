import { requireNativeModule } from 'expo';
import { Linking, Platform } from 'react-native';
import { AppAlert } from '@/components/app-alert';
import type { AppLanguage } from '@/constants/localization';
import type { ExtraLanguage } from '@/constants/localization-extra';

type UpdateResult = { state: 'skipped' | 'available' | 'current' | 'unavailable' | 'downloaded' | 'downloading' | 'failed'; versionCode?: number };
type PlayUpdates = {
  checkPlayUpdate(daily: boolean): Promise<UpdateResult>;
  startPlayUpdate(): Promise<boolean>;
  completePlayUpdate(): Promise<boolean>;
  openPlayStore(): Promise<boolean>;
};
const native = Platform.OS === 'android' ? requireNativeModule<PlayUpdates>('ChatThread') : null;
const copy = {
  en: {
    title: 'App update', check: 'Check for updates', hint: 'Check Google Play for a newer version',
    available: 'A new version is available on Google Play. Download it in the background?',
    current: 'You have the latest version available to this device.',
    unavailable: 'Google Play updates are unavailable right now. Check that the app was installed from Google Play.',
    ready: 'The update is downloaded. Restart the app to install it?',
    download: 'Download', restart: 'Restart', later: 'Later', store: 'Open Play Store', failed: 'The update could not be completed.',
  },
  'zh-Hans': {
    title: '应用更新', check: '检查更新', hint: '在 Google Play 检查新版本',
    available: 'Google Play 上有新版本，是否在后台下载？',
    current: '当前设备已是可用的最新版本。',
    unavailable: '暂时无法检查 Google Play 更新，请确认应用来自 Google Play。',
    ready: '更新已下载，是否重启应用完成安装？',
    download: '下载', restart: '重启', later: '稍后', store: '打开 Play 商店', failed: '更新未能完成。',
  },
  'zh-Hant': {
    title: '應用程式更新', check: '檢查更新', hint: '在 Google Play 檢查新版本',
    available: 'Google Play 上有新版本，是否在背景下載？',
    current: '目前裝置已是可用的最新版本。',
    unavailable: '暫時無法檢查 Google Play 更新，請確認應用程式來自 Google Play。',
    ready: '更新已下載，是否重新啟動以完成安裝？',
    download: '下載', restart: '重新啟動', later: '稍後', store: '開啟 Play 商店', failed: '更新未能完成。',
  },
};
type UpdateCopy = typeof copy.en;
const extraCopy: Record<ExtraLanguage, UpdateCopy> = {
  es: { title: 'Actualización', check: 'Buscar actualizaciones', hint: 'Buscar una versión nueva en Google Play', available: 'Hay una nueva versión en Google Play. ¿Descargarla en segundo plano?', current: 'Tienes la última versión disponible para este dispositivo.', unavailable: 'No se puede comprobar Google Play. Comprueba que instalaste la aplicación desde Google Play.', ready: 'La actualización está descargada. ¿Reiniciar para instalarla?', download: 'Descargar', restart: 'Reiniciar', later: 'Más tarde', store: 'Abrir Play Store', failed: 'No se pudo completar la actualización.' },
  fr: { title: 'Mise à jour', check: 'Rechercher des mises à jour', hint: 'Chercher une nouvelle version sur Google Play', available: 'Une nouvelle version est disponible sur Google Play. La télécharger en arrière-plan ?', current: 'Vous disposez de la dernière version disponible pour cet appareil.', unavailable: 'Google Play est indisponible. Vérifiez que l’application a été installée depuis Google Play.', ready: 'La mise à jour est téléchargée. Redémarrer pour l’installer ?', download: 'Télécharger', restart: 'Redémarrer', later: 'Plus tard', store: 'Ouvrir le Play Store', failed: 'La mise à jour a échoué.' },
  de: { title: 'App-Update', check: 'Nach Updates suchen', hint: 'Bei Google Play nach einer neuen Version suchen', available: 'Eine neue Version ist bei Google Play verfügbar. Im Hintergrund herunterladen?', current: 'Die neueste für dieses Gerät verfügbare Version ist installiert.', unavailable: 'Google Play ist derzeit nicht verfügbar. Prüfe, ob die App aus Google Play installiert wurde.', ready: 'Das Update ist heruntergeladen. Zum Installieren neu starten?', download: 'Herunterladen', restart: 'Neustart', later: 'Später', store: 'Play Store öffnen', failed: 'Das Update konnte nicht abgeschlossen werden.' },
  ja: { title: 'アプリの更新', check: '更新を確認', hint: 'Google Play で新しいバージョンを確認', available: 'Google Play に新しいバージョンがあります。バックグラウンドでダウンロードしますか？', current: 'この端末では最新のバージョンです。', unavailable: 'Google Play を確認できません。Google Play からインストールしたか確認してください。', ready: '更新をダウンロードしました。再起動してインストールしますか？', download: 'ダウンロード', restart: '再起動', later: '後で', store: 'Play ストアを開く', failed: '更新を完了できませんでした。' },
  ko: { title: '앱 업데이트', check: '업데이트 확인', hint: 'Google Play에서 새 버전 확인', available: 'Google Play에 새 버전이 있습니다. 백그라운드에서 다운로드할까요?', current: '이 기기에서 사용 가능한 최신 버전입니다.', unavailable: 'Google Play를 확인할 수 없습니다. Google Play에서 설치했는지 확인하세요.', ready: '업데이트가 다운로드되었습니다. 다시 시작하여 설치할까요?', download: '다운로드', restart: '다시 시작', later: '나중에', store: 'Play 스토어 열기', failed: '업데이트를 완료하지 못했습니다.' },
  pt: { title: 'Atualização', check: 'Verificar atualizações', hint: 'Procurar uma nova versão no Google Play', available: 'Uma nova versão está disponível no Google Play. Baixar em segundo plano?', current: 'Você tem a versão mais recente disponível para este dispositivo.', unavailable: 'Não foi possível verificar o Google Play. Confirme que o app foi instalado pelo Google Play.', ready: 'A atualização foi baixada. Reiniciar para instalar?', download: 'Baixar', restart: 'Reiniciar', later: 'Mais tarde', store: 'Abrir Play Store', failed: 'Não foi possível concluir a atualização.' },
  ru: { title: 'Обновление', check: 'Проверить обновления', hint: 'Проверить новую версию в Google Play', available: 'В Google Play доступна новая версия. Скачать в фоне?', current: 'Установлена последняя доступная для устройства версия.', unavailable: 'Не удалось проверить Google Play. Убедитесь, что приложение установлено из Google Play.', ready: 'Обновление скачано. Перезапустить для установки?', download: 'Скачать', restart: 'Перезапустить', later: 'Позже', store: 'Открыть Play Маркет', failed: 'Не удалось завершить обновление.' },
  ar: { title: 'تحديث التطبيق', check: 'التحقق من التحديثات', hint: 'البحث عن إصدار جديد في Google Play', available: 'يتوفر إصدار جديد في Google Play. هل تريد تنزيله في الخلفية؟', current: 'لديك أحدث إصدار متاح لهذا الجهاز.', unavailable: 'تعذر التحقق من Google Play. تأكد من تثبيت التطبيق من Google Play.', ready: 'تم تنزيل التحديث. هل تريد إعادة التشغيل للتثبيت؟', download: 'تنزيل', restart: 'إعادة التشغيل', later: 'لاحقًا', store: 'فتح متجر Play', failed: 'تعذر إكمال التحديث.' },
  hi: { title: 'ऐप अपडेट', check: 'अपडेट जाँचें', hint: 'Google Play पर नया संस्करण जाँचें', available: 'Google Play पर नया संस्करण उपलब्ध है। बैकग्राउंड में डाउनलोड करें?', current: 'इस डिवाइस के लिए नवीनतम संस्करण है।', unavailable: 'Google Play जाँच नहीं हो सकी। सुनिश्चित करें कि ऐप Google Play से इंस्टॉल है।', ready: 'अपडेट डाउनलोड हो गया है। इंस्टॉल करने के लिए रीस्टार्ट करें?', download: 'डाउनलोड', restart: 'रीस्टार्ट', later: 'बाद में', store: 'Play Store खोलें', failed: 'अपडेट पूरा नहीं हो सका।' },
  id: { title: 'Pembaruan aplikasi', check: 'Periksa pembaruan', hint: 'Cari versi baru di Google Play', available: 'Versi baru tersedia di Google Play. Unduh di latar belakang?', current: 'Versi ini yang terbaru untuk perangkat ini.', unavailable: 'Google Play tidak dapat diperiksa. Pastikan aplikasi dipasang dari Google Play.', ready: 'Pembaruan telah diunduh. Mulai ulang untuk memasang?', download: 'Unduh', restart: 'Mulai ulang', later: 'Nanti', store: 'Buka Play Store', failed: 'Pembaruan gagal diselesaikan.' },
  it: { title: 'Aggiornamento', check: 'Verifica aggiornamenti', hint: 'Cerca una nuova versione su Google Play', available: 'È disponibile una nuova versione su Google Play. Scaricarla in background?', current: 'Hai l’ultima versione disponibile per questo dispositivo.', unavailable: 'Google Play non è disponibile. Verifica che l’app sia stata installata da Google Play.', ready: 'Aggiornamento scaricato. Riavviare per installarlo?', download: 'Scarica', restart: 'Riavvia', later: 'Più tardi', store: 'Apri Play Store', failed: 'Impossibile completare l’aggiornamento.' },
  tr: { title: 'Uygulama güncellemesi', check: 'Güncellemeleri denetle', hint: 'Google Play’de yeni sürümü kontrol et', available: 'Google Play’de yeni sürüm var. Arka planda indirilsin mi?', current: 'Bu cihaz için mevcut en güncel sürüm yüklü.', unavailable: 'Google Play denetlenemedi. Uygulamanın Google Play’den yüklendiğini doğrulayın.', ready: 'Güncelleme indirildi. Yüklemek için yeniden başlatılsın mı?', download: 'İndir', restart: 'Yeniden başlat', later: 'Daha sonra', store: 'Play Store’u aç', failed: 'Güncelleme tamamlanamadı.' },
};
export function playUpdateCopy(language: AppLanguage) {
  return copy[language as keyof typeof copy] ?? extraCopy[language as ExtraLanguage] ?? copy.en;
}

let checking = false;
let showing = false;
let tracking = false;
let timer: ReturnType<typeof setTimeout> | undefined;
let idlePolls = 0;
let active = true;

export async function openPlayStore(language: AppLanguage) {
  try {
    if (await native?.openPlayStore()) return;
  } catch { /* Fall back to the public listing. */ }
  try {
    await Linking.openURL('https://play.google.com/store/apps/details?id=com.qutiscytale.app');
  } catch {
    alert(language, playUpdateCopy(language).unavailable);
  }
}
function alert(language: AppLanguage, message: string, buttons?: Parameters<typeof AppAlert.alert>[2]) {
  if (showing) return;
  showing = true;
  AppAlert.alert(playUpdateCopy(language).title, message, buttons, { onDismiss: () => { showing = false; } });
}
function stopTracking() {
  tracking = false;
  if (timer) clearTimeout(timer);
  timer = undefined;
}
function schedule(language: AppLanguage) {
  if (timer) clearTimeout(timer);
  if (tracking && active) timer = setTimeout(() => { void poll(language); }, 3000);
}
function ready(language: AppLanguage) {
  stopTracking();
  const c = playUpdateCopy(language);
  alert(language, c.ready, [
    { text: c.later, style: 'cancel' },
    { text: c.restart, onPress: () => { void native?.completePlayUpdate().then((ok) => {
      if (!ok) setTimeout(() => alert(language, c.failed), 0);
    }).catch(() => setTimeout(() => alert(language, c.failed), 0)); } },
  ]);
}
async function poll(language: AppLanguage) {
  if (!native || !tracking || !active) return;
  try {
    const result = await native.checkPlayUpdate(false);
    if (result.state === 'downloaded') { ready(language); return; }
    if (result.state === 'downloading') idlePolls = 0;
    else if (++idlePolls >= 5) {
      stopTracking();
      if (result.state === 'failed') alert(language, playUpdateCopy(language).failed);
      return;
    }
  } catch { if (++idlePolls >= 5) { stopTracking(); return; } }
  schedule(language);
}
export function setPlayUpdateActive(value: boolean, language: AppLanguage) {
  active = value;
  if (!value && timer) { clearTimeout(timer); timer = undefined; }
  if (value && tracking) schedule(language);
}

export async function checkForPlayUpdate(manual: boolean, language: AppLanguage) {
  if (!native || checking || showing) return;
  checking = true;
  const c = playUpdateCopy(language);
  try {
    const result = await native.checkPlayUpdate(!manual);
    if (result.state === 'downloaded') { ready(language); return; }
    if (result.state === 'downloading') { tracking = true; schedule(language); return; }
    if (result.state === 'available' && !tracking) {
      alert(language, c.available, [
        { text: c.later, style: 'cancel' },
        { text: c.download, onPress: () => {
          void native.startPlayUpdate().then((started) => {
            if (started) { tracking = true; idlePolls = 0; schedule(language); }
            else setTimeout(() => alert(language, c.unavailable), 0);
          }).catch(() => setTimeout(() => alert(language, c.unavailable), 0));
        } },
      ]);
    } else if (manual && !tracking) {
      if (result.state === 'current') alert(language, c.current);
      else if (result.state !== 'skipped') alert(language, c.unavailable, [
        { text: c.later, style: 'cancel' }, { text: c.store, onPress: () => { void openPlayStore(language); } },
      ]);
    }
  } catch {
    if (manual) alert(language, c.unavailable);
  } finally { checking = false; }
}
