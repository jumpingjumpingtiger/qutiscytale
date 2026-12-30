(() => {
  const $ = id => document.getElementById(id);
  const ui = {
    en:['Interactive simulation','Explore the connection','Play sequence','Pause','Replay','Previous step','Next step','Select a component to inspect it.'],
    zh:['交互演示','探索通信过程','播放流程','暂停','重播','上一步','下一步','点击组件查看说明。'],
    es:['Simulación interactiva','Explora la conexión','Reproducir','Pausa','Repetir','Paso anterior','Paso siguiente','Selecciona un componente.'],
    fr:['Simulation interactive','Explorer la connexion','Lire la séquence','Pause','Rejouer','Étape précédente','Étape suivante','Sélectionnez un composant.'],
    ru:['Интерактивная схема','Исследуйте соединение','Воспроизвести','Пауза','Повторить','Назад','Далее','Выберите компонент.'],
    ar:['محاكاة تفاعلية','استكشف الاتصال','تشغيل التسلسل','إيقاف مؤقت','إعادة','السابق','التالي','اختر مكوناً.']
  };
  const stories={
    en:['Create an identity','Enter the network','Find nearby devices','Open a connection','Verify each other','Stay in touch','Check group access','Agree on keys','Send a message'],
    zh:['创建身份','进入局域网','发现附近设备','建立连接','互相验证','保持在线','检查群权限','建立密钥','发送消息'],
    es:['Crear identidad','Entrar en la red','Encontrar dispositivos','Abrir conexión','Verificar identidad','Mantener conexión','Acceso al grupo','Acordar claves','Enviar mensaje'],
    fr:['Créer une identité','Rejoindre le réseau','Trouver les appareils','Ouvrir la connexion','Vérifier les pairs','Rester connecté','Vérifier le groupe','Convenir des clés','Envoyer un message'],
    ru:['Создать профиль','Войти в сеть','Найти устройства','Открыть соединение','Проверить друг друга','Оставаться на связи','Проверить группу','Согласовать ключи','Отправить сообщение'],
    ar:['إنشاء هوية','دخول الشبكة','اكتشاف الأجهزة','فتح اتصال','التحقق المتبادل','البقاء متصلاً','فحص المجموعة','اتفاق المفاتيح','إرسال رسالة']
  };
  const storiesIntro={
    en:'Follow the journey. Select any illustration to learn what happens.',
    zh:'跟随动画观察过程，点击图中组件了解发生了什么。',
    es:'Sigue el recorrido y selecciona una ilustración para explorarla.',
    fr:'Suivez le parcours et sélectionnez une illustration pour en savoir plus.',
    ru:'Следите за процессом и выбирайте элементы рисунка.',
    ar:'تابع الرحلة واختر أحد الرسوم لمعرفة ما يحدث.'
  };
  const narration={
    en:['Your device creates an identity and keeps its private keys locally.','Devices can meet when their local networks can reach each other.','A device announces its presence so nearby devices can find it.','Two devices open a protected path for communication.','Both devices check the other’s proof of identity before exchanging messages.','Devices exchange signed signals to keep their presence and group views up to date.','A chain of permissions connects the group owner to an authorized member.','The peers establish the keys needed to protect messages.','The message is locked before it travels and opened by the intended recipient.'],
    zh:['设备创建身份，并将私钥保留在本机。','设备所在的局域网互相可达时，双方才能相遇。','设备发出附近信号，让其他设备发现自己。','两台设备建立受保护的通信路径。','双方先核验彼此的身份凭证，再交换消息。','设备交换签名信号，更新在线状态和群成员视图。','授权链将群根与获得许可的成员连接起来。','双方建立保护消息所需的密钥。','消息在传输前加密，由目标接收方解密。'],
    es:['Tu dispositivo crea una identidad y guarda sus claves privadas localmente.','Los dispositivos se encuentran si sus redes locales son accesibles.','Un dispositivo anuncia su presencia a los vecinos.','Dos dispositivos abren una vía protegida.','Ambos verifican la identidad del otro.','Las señales firmadas actualizan la presencia y el grupo.','Una cadena de permisos conecta la raíz con el miembro autorizado.','Los pares establecen claves para proteger mensajes.','El mensaje se cifra antes del envío y lo abre su destinatario.'],
    fr:['Votre appareil crée une identité et conserve ses clés privées localement.','Les appareils se trouvent si leurs réseaux locaux sont accessibles.','Un appareil annonce sa présence aux voisins.','Deux appareils ouvrent un canal protégé.','Chaque appareil vérifie l’identité de l’autre.','Des signaux signés actualisent la présence et le groupe.','Une chaîne d’autorisations relie la racine au membre.','Les pairs établissent des clés pour protéger les messages.','Le message est chiffré avant l’envoi et ouvert par son destinataire.'],
    ru:['Устройство создаёт идентичность и хранит закрытые ключи локально.','Устройства находят друг друга при доступной локальной сети.','Устройство сообщает соседям о своём присутствии.','Два устройства открывают защищённый канал.','Оба устройства проверяют личность друг друга.','Подписанные сигналы обновляют присутствие и состав группы.','Цепочка разрешений связывает корень с участником.','Устройства устанавливают ключи для защиты сообщений.','Сообщение шифруется перед отправкой и открывается получателем.'],
    ar:['ينشئ الجهاز هوية ويحفظ مفاتيحه الخاصة محلياً.','تلتقي الأجهزة عندما تكون شبكاتها المحلية متاحة.','يعلن الجهاز عن وجوده للأجهزة القريبة.','يفتح جهازان مساراً محمياً للاتصال.','يتحقق كل جهاز من هوية الآخر.','تحدث الإشارات الموقعة حالة الحضور والمجموعة.','تربط سلسلة الأذونات الجذر بالعضو المخول.','تتفق الأجهزة على مفاتيح لحماية الرسائل.','تُشفّر الرسالة قبل الإرسال ويفتحها المستلم المقصود.']
  };
  const referenceLabels={en:'Technical reference',zh:'技术细节',es:'Referencia técnica',fr:'Référence technique',ru:'Технические сведения',ar:'المرجع التقني'};
  const introLabels={en:'Follow a message between two devices. Explore the journey one step at a time.',zh:'跟随一条消息在两台设备之间旅行，逐步探索通信过程。',es:'Sigue un mensaje entre dos dispositivos, paso a paso.',fr:'Suivez un message entre deux appareils, étape par étape.',ru:'Проследите путь сообщения между двумя устройствами.',ar:'تابع رحلة الرسالة بين جهازين خطوة بخطوة.'};
  const glossary = {
    device:['Device','设备','Dispositivo','Appareil','Устройство','الجهاز','Local application and its protected storage.','本机应用及其受保护的存储。'],
    vault:['Keystore','密钥库','Keystore','Keystore','Keystore','مخزن المفاتيح','Android Keystore protects vault storage. Software key operations may occur outside secure hardware.','Android Keystore 保护密钥库存储。部分算法运算可能在安全硬件外执行。'],
    keys:['Hybrid keys','混合密钥','Claves híbridas','Clés hybrides','Гибридные ключи','مفاتيح هجينة','Ed25519 and ML-DSA-65 sign; X-Wing encapsulates a shared secret.','Ed25519 和 ML-DSA-65 用于签名，X-Wing 用于封装共享秘密。'],
    network:['Local network','局域网','Red local','Réseau local','Локальная сеть','الشبكة المحلية','Peers must be reachable on the local network. Access point isolation can prevent traffic.','设备需要在局域网内互相可达。接入点隔离可能阻断通信。'],
    udp:['UDP multicast','UDP 组播','Multicast UDP','Multicast UDP','UDP multicast','بث UDP','Discovery uses multicast at 239.255.77.88:47888.','发现使用 239.255.77.88:47888 组播。'],
    shell:['Discovery shell','发现封装','Capa de descubrimiento','Enveloppe de découverte','Оболочка поиска','غلاف الاكتشاف','A time-window AES-GCM shell obscures discovery packets. It does not authenticate a peer.','时间窗口 AES-GCM 封装遮蔽发现报文，不能替代对端认证。'],
    quic:['QUIC / TLS','QUIC / TLS','QUIC / TLS','QUIC / TLS','QUIC / TLS','QUIC / TLS','QUIC carries encrypted transport streams over UDP. Application identity is verified separately.','QUIC 在 UDP 上提供加密传输流，应用身份另行验证。'],
    fingerprint:['Fingerprint','证书指纹','Huella','Empreinte','Отпечаток','البصمة','The application handshake binds proofs to the connection fingerprint.','应用握手将证明绑定到连接指纹。'],
    initiator:['Initiator','发起方','Iniciador','Initiateur','Инициатор','المبادر','The initiator sends a nonce, certificate chain and hybrid public bundle, then verifies the responder.','发起方发送随机数、证书链和混合公钥包，再验证响应方。'],
    verify:['Verify proofs','验证证明','Verificar pruebas','Vérifier les preuves','Проверка','التحقق','Both sides verify the relevant transcript and signatures before acknowledging the handshake.','双方验证相关握手内容和签名，然后确认握手。'],
    responder:['Responder','响应方','Respondedor','Répondant','Ответчик','المستجيب','The responder returns its nonce and proofs, verifies the initiator proof and acknowledges.','响应方返回随机数和证明，验证发起方证明后确认。'],
    heartbeat:['Heartbeat','心跳','Señal','Signal','Сигнал','نبضة','Signed identity heartbeats advertise presence and are bound to the connection and timestamp.','身份心跳带签名，绑定连接和时间戳，用于报告在线状态。'],
    group:['Group view','群视图','Vista de grupo','Vue du groupe','Состав группы','عرض المجموعة','Group heartbeats include group ID, view code and committed generation information.','群心跳包含群 ID、视图代码及已提交的代际信息。'],
    root:['Root authority','根授权者','Autoridad raíz','Autorité racine','Корневая власть','السلطة الجذرية','The group root anchors the authorization chain.','群根作为授权链的信任起点。'],
    grant:['Grant link','授权链环','Delegación','Lien de délégation','Звено допуска','حلقة التفويض','Each signed link binds group, sequence, grantor and grantee.','每个签名环绑定群、序号、授权者和被授权者。'],
    member:['Member','成员','Miembro','Membre','Участник','العضو','A member must be authorized in the relevant sender view and within the message validity period.','成员需符合发送方当时的授权视图和消息有效期。'],
    kem:['X-Wing KEM','X-Wing KEM','X-Wing KEM','X-Wing KEM','X-Wing KEM','X-Wing KEM','A KEM establishes a shared secret by encapsulation and decapsulation. Group peer exchanges use ephemeral material.','KEM 通过封装和解封装建立共享秘密。群点对点交换使用临时材料。'],
    derive:['Key derivation','密钥派生','Derivación','Dérivation','Вывод ключей','اشتقاق المفاتيح','HKDF derives keys with context binding. Confirmation checks that the peer derived the expected key.','HKDF 结合上下文派生密钥，确认步骤检查对端是否得到预期密钥。'],
    seal:['AES-GCM','AES-GCM','AES-GCM','AES-GCM','AES-GCM','AES-GCM','Authenticated encryption protects content and detects changes to authenticated data.','认证加密保护内容，并检测认证数据是否被修改。'],
    receipt:['Delivery state','投递状态','Estado de entrega','État de livraison','Статус доставки','حالة التسليم','A delivery acknowledgement updates message state. Online presence alone does not prove receipt.','投递回执更新消息状态，在线本身不能证明收到消息。']
  };
  const friendly={
    device:['Device','设备','Dispositivo','Appareil','Устройство','الجهاز'],
    vault:['Safe storage','安全存储','Almacén seguro','Stockage sûr','Защищённое хранилище','تخزين آمن'],
    keys:['Identity keys','身份密钥','Claves de identidad','Clés d’identité','Ключи личности','مفاتيح الهوية'],
    network:['Wi-Fi','Wi-Fi','Wi-Fi','Wi-Fi','Wi-Fi','Wi-Fi'],
    udp:['Nearby signal','附近信号','Señal cercana','Signal proche','Ближний сигнал','إشارة قريبة'],
    shell:['Protected signal','信号封装','Señal protegida','Signal protégé','Защита сигнала','إشارة محمية'],
    quic:['Secure link','加密连接','Enlace seguro','Lien sécurisé','Защищённый канал','رابط آمن'],
    fingerprint:['Link fingerprint','连接指纹','Huella del enlace','Empreinte du lien','Отпечаток канала','بصمة الرابط'],
    initiator:['Device A','设备 A','Equipo A','Appareil A','Устройство A','الجهاز A'],
    verify:['Check identity','核验身份','Verificar identidad','Vérifier l’identité','Проверка личности','فحص الهوية'],
    responder:['Device B','设备 B','Equipo B','Appareil B','Устройство B','الجهاز B'],
    heartbeat:['Presence','在线信号','Presencia','Présence','Присутствие','الحضور'],
    group:['Group view','群成员视图','Grupo','Groupe','Группа','المجموعة'],
    root:['Group root','群根','Raíz del grupo','Racine du groupe','Корень группы','جذر المجموعة'],
    grant:['Permission','授权','Permiso','Autorisation','Разрешение','التفويض'],
    member:['Member','成员','Miembro','Membre','Участник','العضو'],
    kem:['Key exchange','密钥交换','Intercambio de claves','Échange de clés','Обмен ключами','تبادل المفاتيح'],
    derive:['Session key','会话密钥','Clave de sesión','Clé de session','Ключ сеанса','مفتاح الجلسة'],
    seal:['Lock message','加密消息','Cifrar mensaje','Chiffrer le message','Шифрование','تشفير الرسالة'],
    receipt:['Delivery','送达','Entrega','Livraison','Доставка','التسليم']
  };
  const scenes = [
    ['device','vault','keys'],['device','network','udp'],['device','shell','udp'],
    ['device','quic','fingerprint'],['initiator','verify','responder'],
    ['heartbeat','quic','group'],['root','grant','member'],
    ['initiator','kem','derive'],['device','seal','receipt']
  ];
  // Each event is a protocol action, independent of the conceptual component diagram.
  const events = [
    [['Generate','Create device identity key material locally.','在设备本地生成身份密钥材料。'],['Protect','Store protected key material in the local vault.','将密钥材料存入本地受保护的密钥库。'],['Publish public keys','Only public identity material is shared with peers.','仅向对端公开身份公钥材料。']],
    [['Observe network','Read the active network context with the required permissions.','获得权限后读取当前网络上下文。'],['Join multicast','Listen for discovery advertisements on the local network.','在局域网监听组播发现公告。']],
    [['Seal','Wrap the endpoint announcement using the discovery shell.','使用发现封装保护端点公告。'],['Multicast','Send the UDP advertisement to the multicast group.','向组播地址发送 UDP 公告。'],['Open','A reachable peer checks the time window and opens the shell.','可达对端检查时间窗口并打开封装。']],
    [['Endpoint','Read the advertised QUIC endpoint and fingerprint.','读取公布的 QUIC 端点和指纹。'],['QUIC/TLS','Establish the encrypted transport connection.','建立加密传输连接。'],['Bind','Bind subsequent application proofs to the connection fingerprint.','将后续应用证明绑定到连接指纹。']],
    [['attest_hello_v2','A sends its nonce, certificate chain and hybrid public bundle to B.','A 向 B 发送随机数、证书链和混合公钥包。'],['attest_server_v2','B returns its nonce, chain, public bundle and signed proofs.','B 返回随机数、证书链、公钥包和签名证明。'],['attest_client_v2','A verifies B and sends its own proof.','A 验证 B 后发送自己的证明。'],['attest_ok_v2','B verifies A and acknowledges the handshake.','B 验证 A 并确认握手。']],
    [['Identity heartbeat','A signed heartbeat reports identity and presence.','签名身份心跳报告身份与在线状态。'],['Group heartbeat','A signed group heartbeat reports the committed view.','签名群心跳报告已提交的成员视图。'],['Group advertisement','Signed advertisements announce group discovery metadata.','签名群公告发布群发现信息。']],
    [['Root','Start with the group root authority.','从群根授权者开始。'],['Verify links','Check group ID, sequence and each grant signature.','检查群 ID、序号和每环授权签名。'],['Check eligibility','Use the sender view and message expiry to determine eligibility.','根据发送方视图和消息有效期判断资格。']],
    [['03a1 public','The designated group peer creates an ephemeral X-Wing public key.','指定群对端生成临时 X-Wing 公钥。'],['03a3 ready','The responder signals readiness for the exchange.','响应方通知已准备交换。'],['03a2 ciphertext','The responder encapsulates a shared secret and returns the ciphertext.','响应方封装共享秘密并返回密文。'],['03a4 confirm','The initiator decapsulates and sends key confirmation.','发起方解封装并发送密钥确认。'],['Private envelope','Private messages use recipient X-Wing encapsulation and a classical ratchet.','私聊使用接收方 X-Wing 封装及经典棘轮。']],
    [['Seal','Encrypt content with authenticated encryption and bind the context.','使用认证加密加密内容并绑定上下文。'],['Frame','Prefix the QUIC stream frame with its four-byte length.','在 QUIC 流帧前写入四字节长度。'],['Open / receipt','The receiver validates and opens the payload; acknowledgements update delivery state.','接收方验证并解密内容，回执更新投递状态。']]
  ];
  const icons = {
    device:'<rect x="10" y="3" width="16" height="30" rx="4"/><path d="M16 28h4"/>',
    vault:'<rect x="5" y="15" width="26" height="17" rx="4"/><path d="M11 15V9a7 7 0 0 1 14 0v6 M18 21v5"/>',
    keys:'<circle cx="12" cy="13" r="7"/><path d="m17 18 13 13m-5-5 4-4m-8 0 4-4"/>',
    network:'<path d="M3 13q15-15 30 0 M8 19q10-10 20 0 M13 25q5-5 10 0"/><circle cx="18" cy="30" r="1"/>',
    udp:'<path d="M4 18h26m-7-7 7 7-7 7 M5 9h10 M5 27h10"/>',
    shell:'<path d="m18 3 13 5v10c0 8-7 13-13 16C12 31 5 26 5 18V8z"/><path d="m12 18 4 4 8-9"/>',
    quic:'<path d="M3 12h28l-6-6 M33 24H5l6 6 M25 6l6 6-6 6 M11 18l-6 6 6 6"/>',
    fingerprint:'<path d="M5 16a13 13 0 0 1 26 0 M9 20v-4a9 9 0 0 1 18 0v8 M13 27V16a5 5 0 0 1 10 0v11 M18 16v16"/>',
    initiator:'<circle cx="18" cy="10" r="6"/><path d="M6 32v-4a12 12 0 0 1 24 0v4"/>',
    responder:'<circle cx="18" cy="10" r="6"/><path d="M6 32v-4a12 12 0 0 1 24 0v4"/>',
    verify:'<path d="m18 3 13 5v10c0 8-7 13-13 16C12 31 5 26 5 18V8z m-7 15 5 5 9-11"/>',
    heartbeat:'<path d="M2 19h8l5-11 7 21 5-10h7"/>',
    group:'<circle cx="13" cy="11" r="5"/><circle cx="25" cy="13" r="4"/><path d="M3 31v-3a10 10 0 0 1 20 0v3 M23 22a8 8 0 0 1 10 8"/>',
    root:'<path d="m18 3 13 5v10c0 8-7 13-13 16C12 31 5 26 5 18V8z"/><circle cx="18" cy="15" r="4"/>',
    grant:'<rect x="3" y="10" width="15" height="11" rx="5" transform="rotate(-25 10 15)"/><rect x="18" y="17" width="15" height="11" rx="5" transform="rotate(-25 25 22)"/><path d="m12 23 12-10"/>',
    member:'<circle cx="18" cy="10" r="6"/><path d="M6 32v-4a12 12 0 0 1 24 0v4"/>',
    kem:'<circle cx="12" cy="13" r="7"/><path d="m17 18 13 13m-5-5 4-4m-8 0 4-4"/>',
    derive:'<path d="M18 3v9 M18 12 6 22v10 M18 12l12 10v10"/><circle cx="18" cy="12" r="3"/>',
    seal:'<rect x="5" y="15" width="26" height="17" rx="4"/><path d="M11 15V9a7 7 0 0 1 14 0v6 M18 21v5"/>',
    receipt:'<path d="m3 18 7 7 14-16 m-8 16 4 4 14-16"/>'
  };
  const ns='http://www.w3.org/2000/svg', svg=$('lab-svg');
  svg.setAttribute('role','group');
  let stage=0, selected=0, playing=false, timer=null, lang='en';
  const reduced=window.matchMedia('(prefers-reduced-motion: reduce)');
  const narrow=window.matchMedia('(max-width: 600px)');
  function el(tag,attrs={},text) {
    const n=document.createElementNS(ns,tag);
    Object.entries(attrs).forEach(([k,v])=>n.setAttribute(k,v));
    if(text!==undefined)n.textContent=text;
    return n;
  }
  function label(key){return (friendly[key] || glossary[key])[['en','zh','es','fr','ru','ar'].indexOf(lang)] || glossary[key][0]}
  function inspect(i) {
    selected=i;
    $('lab-events').querySelectorAll('button').forEach(b=>b.setAttribute('aria-pressed','false'));
    const key=scenes[stage][i], item=glossary[key];
    $('inspect-title').textContent=label(key);
    $('inspect-body').textContent=lang==='en'?item[6]:lang==='zh'?item[7]:narration[lang][stage];
    svg.querySelectorAll('.lab-node').forEach((n,j)=>{n.classList.toggle('selected',j===i);n.setAttribute('aria-pressed',String(j===i))});
  }
  function scene() {
    svg.replaceChildren();
    const vertical=narrow.matches, width=vertical?400:760, height=vertical?530:350;
    svg.setAttribute('viewBox','0 0 '+width+' '+height);
    const defs=el('defs');
    const gradient=el('linearGradient',{id:'lab-surface',x1:'0',y1:'0',x2:'1',y2:'1'});
    gradient.append(el('stop',{offset:'0%','stop-color':'#28516a'}),el('stop',{offset:'100%','stop-color':'#142b44'}));
    const grid=el('pattern',{id:'lab-grid',width:26,height:26,patternUnits:'userSpaceOnUse'});
    grid.append(el('circle',{cx:2,cy:2,r:1,fill:'#7197a7',opacity:'.32'}));
    defs.append(gradient,grid);svg.append(defs,el('rect',{width,height,fill:'url(#lab-grid)'}));
    const points=vertical?[[200,85],[200,265],[200,445]]:[[125,165],[380,165],[635,165]];
    const accent=['#76e1d1','#83b8ff','#76e1d1'][stage%3];
    const center=points[1];
    // Soft, concentric fields suggest proximity and the invisible network.
    if([1,2,5,7].includes(stage)){
      for(let r of (vertical?[62,82,103]:[70,100,132])){
        const ring=el('circle',{cx:center[0],cy:center[1],r,fill:'none',stroke:accent,'stroke-width':1,opacity:'.20',class:'lab-field'});
        svg.append(ring);
      }
    }
    if(!vertical){
      const art=el('g',{fill:'none',stroke:accent,'stroke-width':1.5,opacity:'.38','pointer-events':'none'});
      if(stage===0){
        for(let x=340;x<=420;x+=16){
          art.append(el('path',{d:'M '+x+' 92 v 14 M '+x+' 224 v 14'}));
        }
      }else if(stage===1 || stage===2){
        for(const x of [125,635]){
          art.append(el('path',{d:'M '+(x-48)+' 102 q 48 -42 96 0 M '+(x-34)+' 112 q 34 -29 68 0 M '+(x-20)+' 121 q 20 -16 40 0'}));
        }
      }else if(stage===3){
        for(const offset of [0,13,26]){
          art.append(el('path',{d:'M 170 '+(119-offset)+' Q 380 '+(55-offset)+' 590 '+(119-offset)}));
          art.append(el('path',{d:'M 170 '+(230+offset)+' Q 380 '+(294+offset)+' 590 '+(230+offset)}));
        }
      }else if(stage===4){
        art.append(el('path',{d:'M 205 91 Q 380 38 555 91 M 555 250 Q 380 305 205 250','stroke-dasharray':'4 5'}));
        art.append(el('path',{d:'M 546 82 l 9 9 -12 2 M 214 242 l -9 8 12 2'}));
      }else if(stage===5){
        art.append(el('path',{d:'M 195 72 h 70 l 12 -14 14 30 13 -20 h 120 l 12 -14 14 30 13 -20 h 100'}));
      }else if(stage===7){
        art.append(el('path',{d:'M 202 98 Q 380 35 558 98 M 558 250 Q 380 315 202 250','stroke-dasharray':'4 6'}));
      }else if(stage===8){
        art.append(el('path',{d:'M 210 83 Q 380 42 550 83 M 210 252 Q 380 290 550 252','stroke-dasharray':'3 8'}));
      }
      svg.append(art);
    }
    function route(path,delay,reverse=false){
      svg.append(el('path',{d:path,fill:'none',stroke:'#527e94','stroke-width':2,'stroke-dasharray':'5 7'}));
      if(!reduced.matches){
        const dot=el('g',{class:'lab-packet'});
        if(stage===8 || stage===4 || stage===7){
          dot.append(el('rect',{x:-10,y:-7,width:20,height:14,rx:3,fill:accent}));
          dot.append(el('path',{d:'M -8 -4 L 0 2 L 8 -4',fill:'none',stroke:'#173654','stroke-width':1.5}));
        }else dot.append(el('circle',{r:5,fill:accent}));
        dot.append(el('animateMotion',{dur:'2.4s',begin:delay+'s',repeatCount:'indefinite',path,keyPoints:reverse?'1;0':'0;1',keyTimes:'0;1',calcMode:'linear'}));
        svg.append(dot);
      }
    }
    if(vertical){
      route('M 200 144 L 200 205',0);
      route('M 200 324 L 200 384',.8);
    }else{
      route('M 187 165 Q 258 120 318 165',0);
      route('M 442 165 Q 510 210 573 165',.8);
      if([4,7,8].includes(stage)){
        route('M 573 195 Q 510 245 442 195',1.2,true);
        route('M 318 195 Q 258 145 187 195',1.6,true);
      }
    }
    if(stage===6 && !vertical){
      // Interlocking rings represent the signed chain of grants.
      for(const x of [220,260,500,540]){
        svg.append(el('ellipse',{cx:x,cy:105,rx:18,ry:9,transform:'rotate(-28 '+x+' 105)',fill:'none',stroke:accent,opacity:'.65','stroke-width':2}));
      }
    }
    const phoneKeys=['device','initiator','responder','member'];
    scenes[stage].forEach((key,i)=>{
      const [x,y]=points[i], isPhone=phoneKeys.includes(key);
      const g=el('g',{class:'lab-node',transform:'translate('+x+' '+y+')',role:'button',tabindex:'0','aria-label':label(key)});
      if(isPhone){
        g.append(el('rect',{x:-38,y:-66,width:76,height:112,rx:15,fill:'url(#lab-surface)',stroke:'#82b6ce','stroke-width':2,class:'node-box'}));
        g.append(el('rect',{x:-30,y:-54,width:60,height:85,rx:9,fill:'#10233b'}));
        g.append(el('rect',{x:-11,y:-60,width:22,height:3,rx:2,fill:'#86b5c8'}));
        g.append(el('rect',{x:-9,y:37,width:18,height:3,rx:2,fill:'#76e1d1'}));
        if(stage===8){
          g.append(el('rect',{x:-24,y:5,width:41,height:10,rx:5,fill:'#4c9eaa'}));
          g.append(el('rect',{x:-19,y:18,width:43,height:7,rx:3,fill:'#50728a'}));
        }else{
          g.append(el('circle',{cx:0,cy:8,r:9,fill:'#254b61',stroke:'#76e1d1','stroke-width':1}));
          g.append(el('path',{d:'M -4 8 l 3 3 5 -6',fill:'none',stroke:'#76e1d1','stroke-width':1.5}));
        }
      }else{
        g.append(el('circle',{cx:0,cy:-9,r:47,fill:'url(#lab-surface)',stroke:'#6097ac','stroke-width':1.5,class:'node-box'}));
        g.append(el('circle',{cx:0,cy:-9,r:39,fill:'none',stroke:'#76e1d1',opacity:'.22'}));
      }
      const icon=el('g',{transform:isPhone?'translate(-16 -30) scale(.9)':'translate(-19 -28) scale(1.08)',stroke:accent,'stroke-width':2,fill:'none','stroke-linecap':'round','stroke-linejoin':'round'});
      const fragment=new DOMParser().parseFromString('<svg xmlns="'+ns+'">'+icons[key]+'</svg>','image/svg+xml');
      Array.from(fragment.documentElement.children).forEach(n=>icon.append(document.importNode(n,true)));
      g.append(icon);
      const name=label(key), words=name.split(' ');
      let lines=[name];
      if(name.length>18 && words.length>1){const mid=Math.ceil(words.length/2);lines=[words.slice(0,mid).join(' '),words.slice(mid).join(' ')]}
      const t=el('text',{class:'lab-svg-label',y:isPhone?63:58});
      lines.forEach((line,j)=>t.append(el('tspan',{x:0,dy:j?18:0},line)));
      g.append(t);
      g.addEventListener('click',()=>inspect(i));
      g.addEventListener('keydown',e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();inspect(i)}});
      svg.append(g);
    });
    inspect(selected);
    $('inspect-title').textContent=stories[lang][stage];
    $('inspect-body').textContent=narration[lang][stage];
    svg.setCurrentTime?.(0);
    svg.unpauseAnimations?.();
  }
  function renderEvents() {
    const container=$('lab-events');container.replaceChildren();
    events[stage].forEach((event,i)=>{
      const b=document.createElement('button');b.type='button';b.textContent=event[0];
      b.addEventListener('click',()=>{
        stop();
        const component=events[stage].length===2?i:Math.min(2,Math.floor(i*3/events[stage].length));
        svg.querySelectorAll('.lab-node').forEach((node,j)=>{
          node.classList.toggle('selected',j===component);
          node.setAttribute('aria-pressed',String(j===component));
        });
        svg.setCurrentTime?.(0);svg.unpauseAnimations?.();
        container.querySelectorAll('button').forEach(x=>x.setAttribute('aria-pressed','false'));
        b.setAttribute('aria-pressed','true');
        $('inspect-title').textContent=event[0];
        $('inspect-body').textContent=lang==='zh'?event[2]:lang==='en'?event[1]:cryptoCopy[lang].steps[stage][1];
        $('lab-play').textContent='▶ '+ui[lang][2];
      });
      b.setAttribute('aria-pressed','false');container.append(b);
    });
  }
  function render() {
    lang=document.documentElement.lang in ui?document.documentElement.lang:'en';
    const u=ui[lang];
    $('lab-kicker').textContent=u[0];$('lab-title').textContent=u[1];
    $('lab-play').textContent=(playing?'Ⅱ ':'▶ ')+(playing?u[3]:u[2]);
    $('lab-replay').textContent='↻ '+u[4];
    $('lab-prev').setAttribute('aria-label',u[5]);$('lab-next').setAttribute('aria-label',u[6]);
    $('lab-count').textContent=String(stage+1).padStart(2,'0')+' / 09';
    $('lab-caption').textContent=storiesIntro[lang];
    $('hero-story').textContent=introLabels[lang];
    $('reference-label').textContent=referenceLabels[lang];
    $('lab-title').textContent=stories[lang][stage];
    $('lab-prev').disabled=stage===0;$('lab-next').disabled=stage===8;
    $('lab-progress').replaceChildren();
    scenes.forEach((_,i)=>{
      const b=document.createElement('button');b.type='button';b.textContent=stories[lang][i];
      b.setAttribute('aria-label',stories[lang][i]);
      if(i===stage)b.setAttribute('aria-current','step');
      b.addEventListener('click',()=>go(i));$('lab-progress').append(b);
    });
    scene();
  }
  function stop(){playing=false;clearInterval(timer);timer=null}
  function go(i){stop();stage=Math.max(0,Math.min(8,i));selected=0;render()}
  $('lab-prev').onclick=()=>go(stage-1);
  $('lab-next').onclick=()=>go(stage+1);
  $('lab-replay').onclick=()=>{selected=0;render()};
  $('lab-play').onclick=()=>{
    if(playing){stop();$('lab-play').textContent='▶ '+ui[lang][2];svg.pauseAnimations?.();return}
    if(stage===8)stage=0;
    playing=true;selected=0;render();
    timer=setInterval(()=>{
      if(stage===8){stop();render();return}
      stage++;selected=0;render();
    },4500);
  };
  window.addEventListener('crypto-language-change',render);
  reduced.addEventListener?.('change',render);
  narrow.addEventListener?.('change',render);
  document.addEventListener('visibilitychange',()=>{if(document.hidden&&playing){stop();render()}});
  render();
})();
