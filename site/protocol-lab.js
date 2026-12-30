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
  function label(key){return glossary[key][['en','zh','es','fr','ru','ar'].indexOf(lang)] || glossary[key][0]}
  function inspect(i) {
    selected=i;
    $('lab-events').querySelectorAll('button').forEach(b=>b.setAttribute('aria-pressed','false'));
    const key=scenes[stage][i], item=glossary[key];
    $('inspect-title').textContent=label(key);
    $('inspect-body').textContent=lang==='zh'?item[7]:lang==='en'?item[6]:cryptoCopy[lang].steps[stage][1];
    svg.querySelectorAll('.lab-node').forEach((n,j)=>{n.classList.toggle('selected',j===i);n.setAttribute('aria-pressed',String(j===i))});
  }
  function scene() {
    svg.replaceChildren();
    const vertical=narrow.matches;
    const width=vertical?340:760, height=vertical?430:300;
    svg.setAttribute('viewBox','0 0 '+width+' '+height);
    const defs=el('defs'), grid=el('pattern',{id:'lab-grid',width:24,height:24,patternUnits:'userSpaceOnUse'});
    grid.append(el('circle',{cx:2,cy:2,r:1,fill:'#517b90',opacity:'.45'}));defs.append(grid);svg.append(defs);
    svg.append(el('rect',{width,height,fill:'url(#lab-grid)'}));
    const points=vertical?[[170,72],[170,215],[170,358]]:[[125,142],[380,142],[635,142]];
    for(let i=0;i<2;i++){
      const x=vertical?170:points[i][0]+85, y=vertical?points[i][1]+55:142;
      const ex=vertical?170:points[i+1][0]-85, ey=vertical?points[i+1][1]-55:142;
      const path='M '+x+' '+y+' L '+ex+' '+ey;
      svg.append(el('path',{d:path,class:'lab-wire'}));
      svg.append(el('path',{d:vertical?'M '+(ex-5)+' '+(ey-7)+' l 5 7 5 -7':'M '+(ex-7)+' '+(ey-5)+' l 7 5 -7 5',stroke:'#76e1d1','stroke-width':2,fill:'none'}));
      if(!reduced.matches){
        const dot=el('circle',{r:4,class:'lab-packet'});
        dot.append(el('animateMotion',{dur:'1.7s',begin:(i*.6)+'s',repeatCount:'indefinite',path}));
        svg.append(dot);
      }
    }
    scenes[stage].forEach((key,i)=>{
      const g=el('g',{class:'lab-node',transform:'translate('+points[i][0]+' '+points[i][1]+')',role:'button',tabindex:'0','aria-label':label(key)});
      g.append(el('rect',{x:-85,y:vertical?-55:-67,width:170,height:vertical?110:134,rx:20,class:'node-box'}));
      const icon=el('g',{transform:vertical?'translate(-16 -45) scale(.88)':'translate(-19 -49) scale(1.05)',stroke:'#76e1d1','stroke-width':2,fill:'none','stroke-linecap':'round','stroke-linejoin':'round'});
      const fragment=new DOMParser().parseFromString('<svg xmlns="'+ns+'">'+icons[key]+'</svg>','image/svg+xml');
      Array.from(fragment.documentElement.children).forEach(n=>icon.append(document.importNode(n,true)));
      g.append(icon);
      const name=label(key);
      const words=name.split(' ');let lines=[name];
      if(name.length>17 && words.length>1){const mid=Math.ceil(words.length/2);lines=[words.slice(0,mid).join(' '),words.slice(mid).join(' ')]}
      const t=el('text',{class:'lab-svg-label',y:vertical?(lines.length>1?0:13):(lines.length>1?13:22)});
      lines.forEach((line,j)=>t.append(el('tspan',{x:0,dy:j?19:0},line)));
      g.append(t,el('text',{class:'lab-svg-small',x:0,y:vertical?44:53},String(i+1).padStart(2,'0')));
      g.addEventListener('click',()=>inspect(i));
      g.addEventListener('keydown',e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();inspect(i)}});
      svg.append(g);
    });
    inspect(selected);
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
    $('lab-caption').textContent=cryptoCopy[lang].steps[stage][0]+' · '+u[7];
    $('lab-prev').disabled=stage===0;$('lab-next').disabled=stage===8;
    $('lab-progress').replaceChildren();
    scenes.forEach((_,i)=>{
      const b=document.createElement('button');b.type='button';b.textContent=String(i+1).padStart(2,'0');
      b.setAttribute('aria-label',cryptoCopy[lang].steps[i][0]);
      if(i===stage)b.setAttribute('aria-current','step');
      b.addEventListener('click',()=>go(i));$('lab-progress').append(b);
    });
    renderEvents();scene();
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
