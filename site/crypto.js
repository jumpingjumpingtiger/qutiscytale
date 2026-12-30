const cryptoCopy = {
  "en": {
    "titles": [
      "Security & communication",
      "From discovery to encrypted delivery",
      "Protocol walkthrough",
      "Architecture",
      "How it works",
      "Guide",
      "Source code",
      "On this page",
      "Security boundaries"
    ],
    "note": "Examples below are schematic and use fictitious values. Discovery metadata is visible to reachable peers after opening the shell. Transport encryption, application identity and message encryption are separate layers. This overview is not an independent security audit. X-Wing use alone does not establish continuous post-quantum forward secrecy.",
    "steps": [
      [
        "Create local keys",
        "The app provisions identity signing and key-encapsulation material on the device. The hybrid identity combines Ed25519, ML-DSA-65 and X-Wing public keys. Android Keystore protects vault storage; this does not mean every algorithm runs in secure hardware."
      ],
      [
        "Join the local network",
        "With the necessary permissions, the app observes the active network and derives a local discovery context. Network changes can make peers unreachable even when Wi-Fi is enabled."
      ],
      [
        "Advertise and discover",
        "UDP multicast advertises an endpoint on 239.255.77.88:47888. The discovery shell uses AES-GCM with a time-window-derived key. This obscures casual inspection but is not a substitute for peer authentication."
      ],
      [
        "Establish QUIC",
        "A discovered endpoint supplies a QUIC port and certificate fingerprint. The peers establish a QUIC/TLS connection and bind the application handshake to the connection fingerprint. Reachability depends on the network."
      ],
      [
        "Verify both peers",
        "The initiator sends a nonce, certificate chain and hybrid public bundle. The responder returns its own nonce and proofs. The initiator verifies and replies with its proof; the responder sends an acknowledgement. Trust depends on certificate and identity validation policy."
      ],
      [
        "Exchange heartbeats",
        "Signed identity and group heartbeats carry presence and group-view information over the authenticated link. Group advertisements are also signed. Timestamps and connection binding help limit replay; presence is an observation, not a delivery receipt."
      ],
      [
        "Check group authorization",
        "A group grant chain links the root authority to successive authorized members. Each link binds the group ID, sequence, grantor and grantee. Message eligibility also depends on the sender’s membership view and expiry."
      ],
      [
        "Establish message keys",
        "For group peers, an ephemeral X-Wing exchange uses public key, ready, ciphertext and confirmation messages. Private messages use a hybrid envelope with recipient encapsulation and a classical ratchet. Key confirmation and retry handling depend on the session path."
      ],
      [
        "Seal, deliver and open",
        "The sender encrypts content with authenticated encryption and sends a framed payload over QUIC. The recipient validates and decrypts it, then updates delivery state. File transfers use separate authenticated chunks. Current private messaging does not provide a continuous post-quantum ratchet."
      ]
    ]
  },
  "zh": {
    "titles": [
      "加密与通信",
      "从局域网发现到加密投递",
      "协议流程",
      "技术架构",
      "工作原理",
      "使用指南",
      "源代码",
      "本页目录",
      "安全边界"
    ],
    "note": "下方示例为示意格式，使用虚构值。能够打开发现外层的对端可读取发现元数据。传输加密、应用身份与消息加密属于不同层。本文不构成独立安全审计。仅使用 X-Wing 不代表具备持续后量子前向保密。",
    "steps": [
      [
        "创建本地密钥",
        "应用在设备上生成身份签名和密钥封装材料。混合身份包含 Ed25519、ML-DSA-65 和 X-Wing 公钥。Android Keystore 保护密钥库存储，并不代表所有算法都在安全硬件内运行。"
      ],
      [
        "进入局域网",
        "获得必要权限后，应用观察当前网络并建立本地发现上下文。即使 Wi-Fi 已开启，网络变化也可能导致设备不可达。"
      ],
      [
        "广播与发现",
        "UDP 组播通过 239.255.77.88:47888 发布端点。发现报文外层采用时间窗口派生密钥的 AES-GCM，能够遮蔽随意查看，但仍需验证对端身份。"
      ],
      [
        "建立 QUIC",
        "发现端点提供 QUIC 端口和证书指纹。双方建立 QUIC/TLS 连接，并将应用层握手绑定到连接指纹。网络必须允许互相访问。"
      ],
      [
        "双向验证",
        "发起方发送随机数、证书链和混合公钥包。响应方返回自己的随机数和证明，发起方验证后返回证明，响应方确认。可信程度取决于证书和身份验证策略。"
      ],
      [
        "交换心跳",
        "经过认证的连接传递签名的身份与群心跳，包含在线状态和群视图信息。群公告也有签名。时间戳和连接绑定限制重放，在线状态不等于消息回执。"
      ],
      [
        "验证群授权链",
        "授权链从群根授权者逐级连接到成员，每一环绑定群 ID、序号、授权者和被授权者。消息接收资格还取决于发送时的成员视图及过期时间。"
      ],
      [
        "建立消息密钥",
        "群内点对点会话通过临时 X-Wing 公钥、就绪、密文和确认报文建立密钥。私聊使用面向接收方的混合封装与经典棘轮。确认和重试依具体会话路径处理。"
      ],
      [
        "加密、投递与解密",
        "发送方使用认证加密封装内容，通过 QUIC 帧发送。接收方验证并解密后更新投递状态。文件使用独立的认证分块。当前私聊尚未实现持续后量子棘轮。"
      ]
    ]
  },
  "es": {
    "titles": [
      "Seguridad y comunicación",
      "Del descubrimiento a la entrega cifrada",
      "Flujo del protocolo",
      "Arquitectura",
      "Funcionamiento",
      "Guía",
      "Código fuente",
      "En esta página",
      "Límites de seguridad"
    ],
    "note": "Los ejemplos son esquemáticos y ficticios. Los metadatos de descubrimiento son visibles a quienes abren la capa. Transporte, identidad y cifrado son capas distintas. Esto no es una auditoría. X-Wing por sí solo no garantiza secreto futuro poscuántico continuo.",
    "steps": [
      [
        "Crear claves locales",
        "El dispositivo genera claves de firma y encapsulación. La identidad híbrida combina Ed25519, ML-DSA-65 y X-Wing. Android Keystore protege el almacenamiento."
      ],
      [
        "Entrar en la red local",
        "Con los permisos necesarios, la aplicación observa la red y prepara el contexto de descubrimiento. La conectividad depende de la red."
      ],
      [
        "Anunciar y descubrir",
        "UDP multicast anuncia el endpoint en 239.255.77.88:47888. Una capa AES-GCM basada en ventanas temporales oculta el contenido a simple vista."
      ],
      [
        "Establecer QUIC",
        "El anuncio incluye el puerto y la huella del certificado. La conexión QUIC/TLS se vincula a la verificación de la aplicación."
      ],
      [
        "Verificar ambos pares",
        "Los pares intercambian nonces, cadenas de certificados y pruebas híbridas. El iniciador verifica la respuesta y envía su prueba; el receptor confirma."
      ],
      [
        "Intercambiar señales",
        "Las señales firmadas anuncian identidad y estado de grupos. Las marcas de tiempo y la vinculación a la conexión limitan la repetición."
      ],
      [
        "Verificar la autorización",
        "Cada enlace firmado conecta la autoridad raíz con un miembro autorizado e incluye grupo y secuencia. La elegibilidad depende de la vista al enviar y la expiración."
      ],
      [
        "Establecer claves de mensaje",
        "Los pares de grupo intercambian claves X-Wing efímeras y confirmaciones. Los mensajes privados usan encapsulación híbrida y un ratchet clásico."
      ],
      [
        "Cifrar y entregar",
        "El emisor cifra con autenticación y envía un frame por QUIC. El receptor verifica y descifra. Los archivos usan bloques autenticados. El chat privado no tiene un ratchet poscuántico continuo."
      ]
    ]
  },
  "fr": {
    "titles": [
      "Sécurité et communication",
      "De la découverte à la livraison chiffrée",
      "Parcours du protocole",
      "Architecture",
      "Fonctionnement",
      "Guide",
      "Code source",
      "Sur cette page",
      "Limites de sécurité"
    ],
    "note": "Les exemples sont schématiques et fictifs. Les métadonnées sont visibles après ouverture de l’enveloppe. Transport, identité et chiffrement sont distincts. Ceci n’est pas un audit. X-Wing seul ne garantit pas une confidentialité persistante post-quantique.",
    "steps": [
      [
        "Créer les clés locales",
        "L’appareil crée les clés de signature et d’encapsulation. L’identité hybride combine Ed25519, ML-DSA-65 et X-Wing. Android Keystore protège le stockage."
      ],
      [
        "Rejoindre le réseau local",
        "Avec les autorisations nécessaires, l’application observe le réseau et prépare le contexte de découverte. La portée dépend du réseau."
      ],
      [
        "Annoncer et découvrir",
        "Le multicast UDP annonce un point d’accès sur 239.255.77.88:47888. Une enveloppe AES-GCM dépendant du temps masque les données à première vue."
      ],
      [
        "Établir QUIC",
        "L’annonce fournit le port et l’empreinte du certificat. La connexion QUIC/TLS est liée à la vérification applicative."
      ],
      [
        "Vérifier les deux pairs",
        "Les pairs échangent des nonces, des certificats et des preuves hybrides. L’initiateur vérifie la réponse et fournit sa preuve, puis le serveur confirme."
      ],
      [
        "Échanger les signaux",
        "Des signaux signés indiquent l’identité et l’état des groupes. Les horodatages et la liaison à la connexion limitent le rejeu."
      ],
      [
        "Vérifier les autorisations",
        "Chaque lien signé relie la racine à un membre autorisé avec un groupe et une séquence. La vue à l’envoi et l’expiration déterminent l’éligibilité."
      ],
      [
        "Établir les clés des messages",
        "Les pairs du groupe échangent des clés X-Wing éphémères et une confirmation. Les messages privés utilisent une encapsulation hybride et un ratchet classique."
      ],
      [
        "Chiffrer et livrer",
        "Le contenu est chiffré avec authentification et envoyé dans une trame QUIC. Le destinataire vérifie et déchiffre. Les fichiers utilisent des blocs authentifiés. Aucun ratchet post-quantique continu en privé."
      ]
    ]
  },
  "ru": {
    "titles": [
      "Безопасность и связь",
      "От обнаружения до зашифрованной доставки",
      "Этапы протокола",
      "Архитектура",
      "Принцип работы",
      "Руководство",
      "Исходный код",
      "На этой странице",
      "Границы безопасности"
    ],
    "note": "Примеры условны и вымышлены. Метаданные доступны после открытия оболочки. Транспорт, идентичность и шифрование разделены. Это не аудит. Один X-Wing не обеспечивает непрерывную постквантовую прямую секретность.",
    "steps": [
      [
        "Создать локальные ключи",
        "Устройство создаёт ключи подписи и инкапсуляции. Гибридная идентичность объединяет Ed25519, ML-DSA-65 и X-Wing. Android Keystore защищает хранилище."
      ],
      [
        "Подключиться к локальной сети",
        "При наличии разрешений приложение наблюдает сеть и готовит контекст обнаружения. Доступность зависит от сети."
      ],
      [
        "Объявить и обнаружить",
        "UDP multicast объявляет адрес на 239.255.77.88:47888. Оболочка AES-GCM с временным окном скрывает данные от беглого просмотра."
      ],
      [
        "Установить QUIC",
        "Объявление содержит порт и отпечаток сертификата. Соединение QUIC/TLS связывается с проверкой приложения."
      ],
      [
        "Проверить обе стороны",
        "Стороны обмениваются nonce, цепочками сертификатов и гибридными доказательствами. Инициатор проверяет ответ, отправляет своё доказательство и получает подтверждение."
      ],
      [
        "Обмениваться сигналами",
        "Подписанные сигналы передают сведения об идентичности и группах. Время и привязка к соединению ограничивают повтор."
      ],
      [
        "Проверить полномочия группы",
        "Каждая подписанная связь ведёт от корня к участнику и содержит группу и номер. Право получения зависит от состава при отправке и срока действия."
      ],
      [
        "Установить ключи сообщений",
        "Участники группы обмениваются временными ключами X-Wing и подтверждением. Личные сообщения используют гибридную инкапсуляцию и классический ratchet."
      ],
      [
        "Зашифровать и доставить",
        "Отправитель шифрует данные с аутентификацией и отправляет кадр QUIC. Получатель проверяет и расшифровывает. Файлы используют защищённые блоки. Непрерывного постквантового ratchet в личном чате нет."
      ]
    ]
  },
  "ar": {
    "titles": [
      "الأمان والاتصال",
      "من الاكتشاف إلى التسليم المشفر",
      "مسار البروتوكول",
      "البنية التقنية",
      "آلية العمل",
      "الدليل",
      "المصدر",
      "في هذه الصفحة",
      "حدود الأمان"
    ],
    "note": "الأمثلة توضيحية وقيمها خيالية. تظهر بيانات الاكتشاف بعد فتح الغلاف. النقل والهوية وتشفير الرسائل طبقات منفصلة. هذا ليس تدقيقاً أمنياً. لا يضمن X-Wing وحده السرية الأمامية المستمرة بعد الكم.",
    "steps": [
      [
        "إنشاء مفاتيح محلية",
        "ينشئ الجهاز مفاتيح التوقيع والتغليف. تجمع الهوية الهجينة Ed25519 وML-DSA-65 وX-Wing ويحمي Android Keystore التخزين."
      ],
      [
        "دخول الشبكة المحلية",
        "بعد منح الأذونات يراقب التطبيق الشبكة ويجهز سياق الاكتشاف. يعتمد الوصول على الشبكة."
      ],
      [
        "الإعلان والاكتشاف",
        "يعلن UDP متعدد البث عن نقطة الاتصال على 239.255.77.88:47888. تغلف البيانات باستخدام AES-GCM ومفتاح مرتبط بالفترة الزمنية."
      ],
      [
        "إنشاء QUIC",
        "يتضمن الإعلان المنفذ وبصمة الشهادة. يرتبط اتصال QUIC/TLS بالتحقق على مستوى التطبيق."
      ],
      [
        "التحقق المتبادل",
        "يتبادل الطرفان القيم العشوائية وسلاسل الشهادات والبراهين الهجينة. يتحقق المبادر ويرسل برهانه ثم يتلقى التأكيد."
      ],
      [
        "تبادل نبضات الحالة",
        "تنقل النبضات الموقعة الهوية وحالة المجموعات. تحد الطوابع الزمنية والربط بالاتصال من إعادة الإرسال."
      ],
      [
        "فحص تفويض المجموعة",
        "تربط كل حلقة موقعة السلطة الجذرية بعضو مخول مع معرّف المجموعة والتسلسل. تعتمد الأهلية على العضوية وقت الإرسال وانتهاء الصلاحية."
      ],
      [
        "إنشاء مفاتيح الرسائل",
        "يتبادل أعضاء المجموعة مفاتيح X-Wing المؤقتة والتأكيد. تستخدم الرسائل الخاصة تغليفاً هجينا وسلسلة مفاتيح تقليدية."
      ],
      [
        "التشفير والتسليم",
        " يشفر المرسل المحتوى بتشفير موثق ويرسله عبر QUIC. يتحقق المستلم ويفك التشفير. تستخدم الملفات أجزاء موثقة. لا تتوفر سلسلة تحديث مستمرة مقاومة للكم في الخاص."
      ]
    ]
  }
};

const language = document.getElementById('language');
function renderCrypto(lang) {
  const copy = cryptoCopy[lang] || cryptoCopy.en;
  document.documentElement.lang = lang;
  document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr';
  document.querySelectorAll('[data-nav]').forEach(el => el.textContent = copy.titles[Number(el.dataset.nav)]);
  document.querySelectorAll('[data-step-title], [data-step-link]').forEach(el => {
    const index = Number(el.dataset.stepTitle ?? el.dataset.stepLink);
    el.textContent = copy.steps[index][0];
  });
  document.querySelectorAll('[data-step-body]').forEach(el => el.textContent = copy.steps[Number(el.dataset.stepBody)][1]);
  document.getElementById('boundary-note').textContent = copy.note;
  document.title = copy.titles[0] + ' — Qutiscytale';
  window.dispatchEvent(new Event('crypto-language-change'));
}
let initial = 'en';
try { const saved = localStorage.getItem('qutiscytale-language'); if (saved in cryptoCopy) initial = saved; } catch {}
language.value = initial;
language.addEventListener('change', () => {
  try { localStorage.setItem('qutiscytale-language', language.value); } catch {}
  renderCrypto(language.value);
});
renderCrypto(initial);
