"use strict";
const $ = id => document.getElementById(id);
const key = location.hash.slice(1) || sessionStorage.getItem("panel");
if (key) sessionStorage.setItem("panel", key);
history.replaceState(null, "", "/");
const names = {auto:"Авто", direct:"Прямой", vk:"VK Звонки"};
let profile = {}, service = {}, mode = "auto", pending = false, busy = false, polling = false;
let bootChanged = false, chosen = false, messageTimer;
let ruleMode="simple", rulesChanged=false;
const toggles=["ru","ads","lan"], lists=["proxy","direct","block"];
let previous=null, samples=[], nextStatus=0;

function bytes(value) {
  const units=["Б","КиБ","МиБ","ГиБ","ТиБ","ПиБ"];
  let unit=0;
  while (value>=1024 && unit<units.length-1) {value/=1024;unit++;}
  return value.toLocaleString("ru-RU",{maximumFractionDigits:unit?1:0})+" "+units[unit];
}
function traffic(now) {
  if (!now) return;
  const dt=previous ? now.time-previous.time : 0;
  const continuous=previous && now.index && previous.index===now.index && dt>0 && dt<6 &&
    now.down>=previous.down && now.up>=previous.up;
  if (!continuous) samples=[];
  const down=continuous ? (now.down-previous.down)/dt : 0;
  const up=continuous ? (now.up-previous.up)/dt : 0;
  previous=now;
  samples=samples.filter(p=>now.time-p.time<=60);
  samples.push({time:now.time,down,up});
  const peak=Math.max(...samples.map(p=>Math.max(p.down,p.up)));
  const x=p=>600-10*(now.time-p.time);
  for (const [direction,field] of [["Down","down"],["Up","up"]]) {
    const y=p=>72-67*p[field]/Math.max(1,peak);
    let path="";
    if (peak) samples.forEach((p,i)=>{
      if (!i) {path=`M${x(p)},${y(p)}`;return;}
      const prev=samples[i-1], mid=(x(prev)+x(p))/2;
      path+=` C${mid},${y(prev)} ${mid},${y(p)} ${x(p)},${y(p)}`;
    });
    $("line"+direction).setAttribute("d",path);
    $("area"+direction).setAttribute("d",path ? `${path} L600,72 L${x(samples[0])},72 Z` : "");
  }
  $("rateDown").textContent=bytes(down)+"/с";
  $("rateUp").textContent=bytes(up)+"/с";
  $("bytesDown").textContent=bytes(now.down);
  $("bytesUp").textContent=bytes(now.up);

  $("total").textContent=bytes(now.total);
}
function routing() {
  const cfg={mode:ruleMode,fallback:$("fallback").value};
  for (const id of toggles) cfg[id]=$(id).checked;
  for (const id of lists) cfg[id]=$(id).value;
  return cfg;
}
function showRules() {
  $("rules").hidden=!profile.loaded;
  $("openRules").hidden=$("rulesHint").hidden=!!profile.loaded;
  if (!profile.loaded) return;
  if (!rulesChanged) {
    const cfg=profile.routing || {};
    ruleMode=cfg.mode || "simple";
    $("fallback").value=cfg.fallback || "proxy";
    for (const id of toggles) $(id).checked=!!cfg[id];
    for (const id of lists) $(id).value=cfg[id] || "";
  }
  document.querySelectorAll("[data-rules]").forEach(el=>el.setAttribute("aria-pressed",el.dataset.rules===ruleMode));
  $("manualRules").hidden=ruleMode!=="normal";
  const selective=ruleMode==="normal" && $("fallback").value==="direct";
  $("exposure").hidden=!(selective || $("ru").checked || $("lan").checked || (ruleMode==="normal" && $("direct").value.trim()));
  $("policyInfo").textContent=(ruleMode==="simple" && lists.some(id=>$(id).value.trim()) ?
    "Свои списки сохранены, но сейчас выключены. " : "")+
    (selective ? "Без совпадения трафик идёт напрямую, в том числе при скрытом имени сайта. " : "Остальной трафик — через VPN. ")+(mode==="vk" ?
      "VK: домен должен быть виден при выборе пути. IPv6 заблокирован." :
      "Скрытые имена сайтов могут не распознаться.");
}
// Same 5×5 sheet and 40 ms per step as Android. Status drives the face, never a click.
let faceFrame=0, faceTarget=0, faceAnimation=0, manualStop=false;
function portrait(online) {
  const target=online ? 24 : 0;
  if (target===faceTarget) return;
  faceTarget=target;
  cancelAnimationFrame(faceAnimation);
  const start=performance.now(), from=faceFrame;
  const animate=(online || manualStop) && !matchMedia("(prefers-reduced-motion: reduce)").matches;
  function draw(now) {
    const step=Math.min(Math.abs(target-from),Math.max(0,Math.round((now-start)/40)));
    faceFrame=animate ? from+Math.sign(target-from)*step : target;
    $("portrait").style.backgroundPosition=`${faceFrame%5*25}% ${Math.floor(faceFrame/5)*25}%`;
    if (faceFrame!==target) faceAnimation=requestAnimationFrame(draw);
  }
  draw(start);
}

function message(text, error=false, hold=false) {
  clearTimeout(messageTimer);
  $("notice").textContent = text;
  $("notice").classList.toggle("error",error);
  $("notice").hidden = !text;
  if (!hold) messageTimer = setTimeout(()=> $("notice").hidden = true, error ? 8500 : 4400);
}
async function api(action, fields={}) {
  if (!key) throw Error("Откройте KiLink из меню приложений.");
  let result;
  try {
    const response = await fetch("/api", {method:"POST", cache:"no-store",
      headers:{"Content-Type":"application/json","X-KiLink":key},body:JSON.stringify({action,...fields})});
    if (!response.ok) throw Error();
    result = await response.json();
  } catch {
    throw Error("Панель недоступна. Откройте KiLink заново из меню приложений.");
  }
  if (result.error==="Неизвестная команда.") throw Error("После обновления выполните kilink --close-panel, затем kilink.");
  if (result.error) throw Error(result.error);
  if (result.profile) {
    profile = result.profile;
    for (const field of ["nodes","titles","sources","groups","scores"]) {
      if (!Array.isArray(profile[field])) profile[field]=[];
    }
  }
  return result;
}
function renderStatus() {
  const active = service.active;
  const online = active && ["online","vk","proxy"].includes(service.phase);
  const states = {proxy:"Прокси подключён",online:"VPN подключён",vk:"Туннель VK запущен",starting:"Подключение…",
    retry:"Переподключение…",auth:"VK отклонил вход"};
  document.body.classList.toggle("running", !!active);
  document.body.classList.toggle("connected", !!online);
  portrait(online);
  if (!active) manualStop=false;
  $("state").textContent = active ? (states[service.phase] || "Служба запущена") :
    service.state === "failed" ? "Ошибка запуска" : "VPN отключён";
  $("phase").textContent = online ? "Служба работает" : active ? "VPN активен" : "Обычная сеть";
  const running = profile.loaded && !profile.dirty && (service.manual ? profile.mode : profile.boot);
  $("subtitle").textContent = active ?
    service.phase === "auth" ? "Отключите VPN и проверьте аккаунт и лимиты VK." :
    (names[running] ? names[running]+" · " : "")+"Закрытие вкладки не прервёт работу VPN." :
    "Выберите режим и нажмите «Подключить».";
  if (!active && mode!=="vk" && $("capture").value==="proxy") {
    $("subtitle").textContent="Запустится только прокси на 127.0.0.1:"+$("port").value+". Остальной трафик пойдёт напрямую.";
  } else if (ruleMode==="normal" && $("fallback").value==="direct" && (!active || !rulesChanged)) {
    $("subtitle").textContent="VPN только для выбранных адресов. Остальной трафик идёт напрямую.";
  }
  $("power").disabled = !service.state;
  $("systemProxy").disabled = !service.desktop && service.phase!=="proxy";
  $("systemProxy").textContent = service.desktop ? "Вернуть прежний прокси" : "Включить системный прокси";
  $("access").textContent = service.access ? "Отозвать разрешение" : "Разрешить для моего пользователя";
  $("current").textContent=mode==="vk" ? profile.peer || "Добавьте ссылку участника" :
    profile.nodes?.[profile.selected] ? nodeName(profile.selected)+" · "+profile.nodes[profile.selected] :
      (profile.loaded ? "Добавьте сервер или подписку" : "Профиль закрыт");
  if (service.phase==="proxy") $("subtitle").textContent="Только локальный прокси · приложения без прокси выходят напрямую.";
  $("action").textContent = active ? "Отключить" : "Подключить";
  $("save").disabled = !!active;
  $("hint").textContent = active ? "Чтобы сохранить изменения, отключите VPN." :
    service.access ? "Доступ разрешён для этого пользователя." : "Без пароля — в разделе «Настройки».";
  if (!bootChanged) $("enabled").checked = !!service.enabled;
  $("boot").disabled = !$("enabled").checked;
}
function button(text, title, action) {
  const el=document.createElement("button");
  el.title=title;
  el.textContent=text;
  el.onclick=action;
  return el;
}
function nodeName(index) {
  const group=profile.groups?.[index];
  return profile.titles?.[index] || `${profile.sources?.[group]?.name || "Сервер"} №${index+1}`;
}
function visibleNodes() {
  const query=$("search").value.trim().toLowerCase(), group=$("group").value;
  const rows=[];
  profile.nodes?.forEach((item,index)=>{
    const source=profile.sources?.[profile.groups?.[index]];
    if (group!=="" ? String(profile.groups?.[index])!==group : source?.enabled===false) return;
    const title=nodeName(index);
    if (!`${title} ${item} ${source?.name||""}`.toLowerCase().includes(query)) return;
    const ms=profile.scores?.[index];
    rows.push({index,title,item,ms,disabled:source?.enabled===false});
  });
  if ($("order").value==="name") rows.sort((a,b)=>a.title.localeCompare(b.title,"ru",{numeric:true}));
  const score=row=>row.ms>0 ? row.ms : Infinity;
  if ($("order").value==="speed") rows.sort((a,b)=>score(a)-score(b));
  return rows;
}
function render() {
  if (profile.loaded && !chosen) mode=profile.mode;
  if (profile.loaded && !bootChanged) $("boot").value=profile.boot;
  $("load").textContent = !profile.loaded ? "Открыть профиль" :
    pending || profile.dirty ? "Сбросить изменения" : "Обновить профиль";
  $("dirty").hidden = !(pending || profile.dirty);
  showRules();
  showNetwork();
  showGroups();
  document.querySelectorAll("[data-mode]").forEach(el=>el.setAttribute("aria-pressed",el.dataset.mode===mode));
  $("xray").hidden=mode==="vk";
  $("vk").hidden=mode!=="vk";
  $("vkAccount").hidden=mode!=="vk";
  $("explain").textContent=mode==="auto" ? "При сбое KiLink попробует следующий сервер из того же профиля." :
    "Используется один сервер. При обрыве KiLink подключится к нему снова.";
  const rows=visibleNodes();
  $("count").textContent = !profile.loaded ? "Профиль закрыт" : mode==="vk" ? "" :
    `${rows.length} из ${profile.nodes.length}`;
  $("measure").disabled=!rows.some(row=>!row.disabled && !row.item.startsWith("HYSTERIA"));
  const list=$("nodes");
  list.replaceChildren();
  if (!rows.length) {
    const empty=document.createElement("p");
    empty.textContent=!profile.loaded ? "Откройте профиль или вставьте новую ссылку." :
      profile.nodes.length ? "Нет совпадений. Проверьте поиск и активные подписки." : "Добавьте сервер или подписку.";
    list.append(empty);
  }
  rows.forEach(({item,index,title,ms,disabled})=>{
    const row=document.createElement("div");
    row.className="node";
    const selected=index===profile.selected;
    const node=button(`${selected?"✓  ":""}${title}`,title+" · "+item,()=>edit("select",{index}));
    node.disabled=disabled;
    node.setAttribute("aria-pressed",selected);
    if (ms!==undefined && ms!==null) {
      const delay=document.createElement("span");
      delay.className="delay";
      delay.textContent=ms>0 ? `${ms} мс` : "Нет ответа";
      node.prepend(delay);
    }
    const details=document.createElement("small");
    const source=profile.sources[profile.groups[index]];
    details.textContent=item+(source && !$("group").value ? " · "+source.name : "")+` · №${index+1}`;
    node.append(details);
    node.classList.toggle("selected",selected);
    row.append(node,button("×","Удалить сервер",()=>{
      if (confirm(`Удалить «${title}»?`)) edit("remove",{index});
    }));
    list.append(row);
  });
  $("participant").hidden=!profile.peer;
  $("peer").textContent=profile.peer || "";
  $("source").textContent=profile.calls ? "Данные звонков сохранены" : profile.linked ?
    "Доступ из ссылки" : profile.account && !profile.expired ? "Через ваш аккаунт VK" : "Для этой ссылки войдите в VK";
  $("account").textContent=profile.account ? `VK ID ${profile.account}${profile.expired?" · Войдите заново":""}` :
    "Для ссылок с данными звонков вход не требуется.";
  $("logout").hidden=!profile.account;
  if (profile.client && !$("client").value) $("client").value=profile.client;
  renderStatus();
}
async function refresh(force=true) {
  if (busy || polling) return;
  const full=force || performance.now()>=nextStatus;
  if (!full && !service.active) return;
  polling=true;
  try {
    const result=await api(full?"status":"traffic");
    if (busy) return;
    traffic(result.traffic);
    if (!full) return;
    nextStatus=performance.now()+3800;
    service=result.service;
    renderStatus();
  } catch(e) {
    nextStatus=0;
    $("power").disabled=true;
    $("state").textContent="Нет связи с панелью";
    message(e.message,true,true);
  } finally {polling=false;}
}
async function run(work, progress="Выполняем…") {
  if (busy) return;
  busy=true;
  document.body.classList.add("busy");
  document.querySelector("main").inert=true;
  message(progress,false,true);
  try {
    const result=await work();
    message(result?.message || "");
  } catch(e) {message(e.message,true);}
  finally {
    busy=false;
    document.body.classList.remove("busy");
    document.querySelector("main").inert=false;
    render();
    await refresh();
  }
}
async function unlock() {
  if (!profile.loaded) {
    await api("load");
    if (!chosen && !$("xlink").value.trim() && !$("link").value.trim()) mode=profile.mode;
    else chosen=true;
    if (!bootChanged) $("boot").value=profile.boot;
  }
}
function edit(action, fields) {
  return run(async()=>{ await unlock(); return api(action,fields); });
}
async function paste() {
  const isVK=mode==="vk";
  const input=$(isVK?"link":"xlink");
  if (!input.value.trim()) throw Error("Сначала вставьте ссылку.");
  let result;
  try {
    result=await api(isVK?"participant":"import",{text:input.value.trim(),name:$("sourceName").value,format:$("responseFormat").value});
  } catch(e) {
    if (!isVK) reportImport(e.message,true);
    throw e;
  }
  if (!isVK) {
    reportImport(result.message,false);
    $("responseFormat").value="auto";
    $("sourceName").value=$("search").value="";
    showGroups();
    if (profile.sources.length) $("group").value=String(profile.sources.length-1);
    else reportImport("Работает старая панель. Сохраните изменения и заново откройте KiLink после обновления.",true);
  }
  input.value="";
  if (isVK && !profile.calls && !profile.linked && (!profile.account || profile.expired)) {
    $("auth").open=true;
    return {message:"Ссылка добавлена. Перед подключением войдите в VK ID."};
  }
  return result.message ? result : {message:"Ссылка добавлена. Сохраните профиль или подключитесь."};
}
function reportImport(text,error) {
  const el=$("importResult");
  el.hidden=!text;
  el.textContent=text;
  el.style.color=error?"var(--orange)":"var(--mint)";
}
$("xlink").oninput=()=>reportImport("");
function save(start) {
  return run(async()=>{
    const first=!profile.loaded;
    await unlock();
    if ($(mode==="vk"?"link":"xlink").value.trim()) await paste();
    if (first && start && (!chosen || (mode!=="vk" && !networkChanged && profile.network?.capture==="proxy")))
      return {message:"Проверьте сохранённый режим и нажмите «Подключить»."};
    const result=await api(start?"start":"save",{mode,boot:$("boot").value,enabled:$("enabled").checked,
      network:networkChanged ? network() : profile.network, routing:rulesChanged ? routing() : profile.routing});
    pending=chosen=bootChanged=rulesChanged=networkChanged=false;
    reportImport("");
    return result;
  });
}
$("profileModes").append(document.querySelector("#home .modes").cloneNode(true));
document.querySelectorAll("[data-mode]").forEach(el=>{
  el.onclick=()=>{mode=el.dataset.mode;pending=chosen=true;render();};
});
$("load").onclick=()=>run(async()=>{
  const discard=pending||profile.dirty;
  const result=await api("load");
  pending=chosen=bootChanged=rulesChanged=networkChanged=false;
  for (const id of ["link","xlink","address","password","hashes"]) $(id).value="";
  return (!discard && await renew()) || result;
});
$("openRules").onclick=()=>run(async()=>{await unlock();});
function changeRules() {
  rulesChanged=pending=true;
  $("dirty").hidden=false;
  $("load").textContent="Сбросить изменения";
  showRules();
  renderStatus();
}
for (const id of [...toggles,...lists,"fallback"]) $(id).oninput=changeRules;
document.querySelectorAll("[data-rules]").forEach(el=>{
  el.onclick=()=>{ruleMode=el.dataset.rules;changeRules();};
});
$("enabled").onchange=$("boot").onchange=()=>{bootChanged=pending=true;render();};
$("save").onclick=()=>save(false);
$("power").onclick=()=>service.active ? run(async()=>{
  const result=await api("stop");
  manualStop=true;
  return result;
}) : save(true);
$("apply").onclick=$("import").onclick=()=>run(async()=>{await unlock();return paste();});
$("forget").onclick=()=>edit("forget");
$("logout").onclick=()=>edit("logout");
$("manual").onclick=()=>run(async()=>{
  await unlock();
  const result=await api("manual",{peer:$("address").value,hashes:$("hashes").value,
    password:$("password").value,workers:$("workers").value});
  $("password").value=$("hashes").value="";
  $("manual").closest("details").open=false;
  return result;
});
$("login").onclick=()=>{
  const popup=window.open("about:blank","_blank");
  if (!popup) return message("Разрешите открытие вкладки VK ID.",true);
  popup.opener=null;
  run(async()=>{
    try {
      await unlock();
      const {url}=await api("login",{client:$("client").value});
      popup.location.replace(url);
      return {message:"Подтвердите вход в VK ID и вернитесь в эту вкладку."};
    } catch(e) {popup.close();throw e;}
  });
};
window.addEventListener("focus",async()=>{
  if (busy || !profile.loaded) return;
  try {await api("view");render();} catch(e) {message(e.message,true);}
});
let networkChanged=false;
function network() {
  return {capture:$("capture").value, port:Number($("port").value), dns:$("dns").value.trim(), mtu:Number($("mtu").value)};
}
function showNetwork() {
  if (!networkChanged) {
    const net=profile.network||{};
    $("capture").value=net.capture||"tun";
    $("dns").value=net.dns||"";
    $("mtu").value=net.mtu||1280;
    $("port").value=net.port||10809;
  }
  const proxy=$("capture").value==="proxy";
  $("tunOptions").hidden=proxy;
  $("proxyOptions").hidden=$("capture").value==="tun";
  $("netHint").textContent=proxy ? "Укажите адрес прокси в приложениях. Туннель и блокировка при сбое выключены. VK всегда использует TUN." :
    $("capture").value==="both" ? "TUN работает для вашей учётной записи. Приложения также могут использовать HTTP или SOCKS5 на одном порту. VK использует только TUN." :
    "Рекомендуется. Трафик пользователя проходит через TUN с учётом правил. VK всегда использует TUN.";
}
for (const id of ["capture","port","dns","mtu"]) $(id).oninput=()=>{
  networkChanged=pending=true;
  showNetwork();
  renderStatus();
  $("dirty").hidden=false;
  $("load").textContent="Сбросить изменения";
};
function showGroups() {
  const sel=$("group"), current=sel.value;
  sel.replaceChildren(new Option("Все профили",""));
  profile.sources?.forEach((item,index)=>sel.add(new Option(item.name+(item.enabled===false?" · выкл.":""),index)));
  if (current && profile.sources?.[Number(current)]) sel.value=current;
  const source=sel.value!=="" && profile.sources?.[Number(sel.value)];
  $("feed").hidden=!source;
  if (!source) return;
  $("deleteSource").hidden=false;
  $("refreshSource").hidden=$("autoLabel").hidden=!source.refresh;
  $("useSource").checked=source.enabled!==false;
  $("autoSource").checked=!!source.auto;
  $("autoSource").disabled=!$("useSource").checked;
  $("restoreSource").hidden=!source.rollback;
  const info=["Серверов: "+profile.groups.filter(i=>i===Number(sel.value)).length];
  if (source.skipped) info.push("Пропущено: "+source.skipped);
  if (source.updated) info.push("Обновлено: "+new Date(source.updated*1000).toLocaleString("ru-RU"));
  const usage=source.usage||{};
  if ("download" in usage || "upload" in usage || usage.total)
    info.push("Трафик: "+bytes((usage.download||0)+(usage.upload||0))+(usage.total?" из "+bytes(usage.total):""));
  if (usage.expire) info.push((usage.expire*1000>Date.now()?"До ":"Срок истёк: ")+new Date(usage.expire*1000).toLocaleDateString("ru-RU"));
  $("feedInfo").textContent=info.join(" · ");
}
async function renew() {
  if (!profile.loaded || profile.dirty) return;
  const due=profile.sources.map((s,group)=>({s,group})).filter(({s})=>
    s.refresh && s.enabled && s.auto && Date.now()/1000-(s.updated||0)>=86400);
  if (!due.length || (await api("status")).service.active) return;
  let failed=0;
  for (const {group} of due) {
    message("Обновляем отмеченные подписки…",false,true);
    try {await api("refreshSource",{group});} catch {failed++;}
  }
  const count=due.length-failed;
  return {message:`Обновлено: ${count}. Ошибок: ${failed}. `+(count?"Проверьте и сохраните изменения.":"Сохранены прежние серверы.")};
}
$("order").value=localStorage.getItem("serverOrder")||"speed";
$("order").onchange=()=>{localStorage.setItem("serverOrder",$("order").value);render();};
$("measure").onclick=()=>run(async()=>{
  const targets=new Map();
  for (const row of visibleNodes()) {
    if (!row.disabled && !row.item.startsWith("HYSTERIA"))
      targets.set(row.item.split(" · ").at(-1),row.index);
  }
  const indices=[...targets.values()];
  for (let i=0;i<indices.length;i+=8) {
    message(`Замеряем TCP через текущую сеть: ${i} из ${indices.length}…`,false,true);
    await api("measure",{indices:indices.slice(i,i+8)});
  }
  return {message:"Задержка TCP через текущую сеть. Доступ в интернет через VPN не проверялся."};
});
for (const [id,option] of [["useSource","enabled"],["autoSource","auto"]]) {
  $(id).onchange=()=>edit("configureSource",{group:$("group").value,option,value:$(id).checked});
}
$("restoreSource").onclick=()=>{
  if (confirm("Вернуть предыдущую копию подписки и приостановить автообновление?"))
    edit("restoreSource",{group:$("group").value});
};
$("search").oninput=$("group").onchange=render;
$("refreshSource").onclick=()=>edit("refreshSource",{group:$("group").value});
$("deleteSource").onclick=()=>{
  if (!confirm("Удалить этот профиль вместе с серверами?")) return;
  const group=$("group").value;
  $("group").value="";
  edit("deleteSource",{group});
};
$("file").onchange=async()=>{
  const file=$("file").files[0];
  if (!file) return;
  $("file").value="";
  if (file.size>1048576) return message("Файл больше 1 МиБ.",true);
  $("xlink").value=await file.text();
  reportImport("");
  if (!$("sourceName").value) $("sourceName").value=file.name.replace(/\.[^.]*$/,"");
};
$("access").onclick=()=>run(()=>api(service.access?"revoke":"grant"),"Подтвердите изменение доступа в системном окне.");
$("systemProxy").onclick=()=>run(()=>api("systemProxy"));
function tab(id) {
  document.querySelectorAll("[data-tab]").forEach(el=>{
    $(el.dataset.tab).hidden=el.dataset.tab!==id;
    el.setAttribute("aria-pressed",el.dataset.tab===id);
  });
}
document.querySelectorAll("[data-tab]").forEach(el=>{el.onclick=()=>tab(el.dataset.tab);});
$("manage").onclick=()=>tab("profiles");
function theme(light) {
  document.documentElement.classList.toggle("light",light);
  $("theme").textContent=light?"☾":"☼";
}
theme(localStorage.getItem("appearance")==="light");
$("theme").onclick=()=>{
  const light=!document.documentElement.classList.contains("light");
  theme(light);
  localStorage.setItem("appearance",light?"light":"dark");
};
tab("home");
render();
run(async()=>{
  await api("view");
  return renew();
},"Открываем панель…");
setInterval(()=>{if (!document.hidden) refresh(false);},1000);
document.addEventListener("visibilitychange",()=>{if (!document.hidden) refresh();});
