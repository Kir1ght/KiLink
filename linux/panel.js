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
  const cfg={mode:ruleMode};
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
    for (const id of toggles) $(id).checked=!!cfg[id];
    for (const id of lists) $(id).value=cfg[id] || "";
  }
  document.querySelectorAll("[data-rules]").forEach(el=>el.setAttribute("aria-pressed",el.dataset.rules===ruleMode));
  $("manualRules").hidden=ruleMode!=="normal";
  $("exposure").hidden=!($("ru").checked || $("lan").checked || (ruleMode==="normal" && $("direct").value.trim()));
  $("policyInfo").textContent=(ruleMode==="simple" && lists.some(id=>$(id).value.trim()) ?
    "Свои списки сохранены, но сейчас выключены. " : "")+
    "Остальной трафик — через VPN. "+(mode==="vk" ?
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
  if (result.error) throw Error(result.error);
  if (result.profile) profile = result.profile;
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
  }
  $("power").disabled = !service.state;
  $("systemProxy").disabled = !service.desktop && service.phase!=="proxy";
  $("systemProxy").textContent = service.desktop ? "Вернуть прежний прокси" : "Включить системный прокси";
  $("access").textContent = service.access ? "Отозвать разрешение" : "Разрешить для моего пользователя";
  $("current").textContent=mode==="vk" ? profile.peer || "Добавьте ссылку участника" :
    profile.nodes?.[profile.selected] || (profile.loaded ? "Добавьте сервер или подписку" : "Профиль закрыт");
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
  $("count").textContent = profile.loaded ? `${profile.nodes.length} / 512` : "Профиль закрыт";
  const list=$("nodes");
  list.replaceChildren();
  if (!profile.nodes?.length) {
    const empty=document.createElement("p");
    empty.textContent=profile.loaded ? "Добавьте сервер или подписку." : "Откройте профиль или вставьте новую ссылку.";
    list.append(empty);
  }
  profile.nodes?.forEach((item,index)=>{
    if ($("group").value!=="" && String(profile.groups[index])!==$("group").value) return;
    if (!item.toLowerCase().includes($("search").value.trim().toLowerCase())) return;
    const row=document.createElement("div");
    row.className="node";
    const selected=index===profile.selected;
    const node=button(`${selected?"✓  ":""}${item}`,item,()=>edit("select",{index}));
    node.classList.toggle("selected",selected);
    row.append(node,button("×","Удалить сервер",()=>edit("remove",{index})));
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
  const result=await api(isVK?"participant":"import",{text:input.value.trim(), name:$("sourceName").value});
  if (!isVK) {
    $("sourceName").value=$("search").value="";
    showGroups();
    $("group").value=String(profile.sources.length-1);
  }
  input.value="";
  if (isVK && !profile.calls && !profile.linked && (!profile.account || profile.expired)) {
    $("auth").open=true;
    return {message:"Ссылка добавлена. Перед подключением войдите в VK ID."};
  }
  return result.message ? result : {message:"Ссылка добавлена. Сохраните профиль или подключитесь."};
}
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
    return result;
  });
}
$("profileModes").append(document.querySelector("#home .modes").cloneNode(true));
document.querySelectorAll("[data-mode]").forEach(el=>{
  el.onclick=()=>{mode=el.dataset.mode;pending=chosen=true;render();};
});
$("load").onclick=()=>run(async()=>{
  const result=await api("load");
  pending=chosen=bootChanged=rulesChanged=networkChanged=false;
  for (const id of ["link","xlink","address","password","hashes"]) $(id).value="";
  return result;
});
$("openRules").onclick=()=>run(async()=>{await unlock();});
function changeRules() {
  rulesChanged=pending=true;
  $("dirty").hidden=false;
  $("load").textContent="Сбросить изменения";
  showRules();
}
for (const id of [...toggles,...lists]) $(id).oninput=changeRules;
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
  $("proxyOptions").hidden=!proxy;
  $("netHint").textContent=proxy ? "Укажите адрес прокси в приложениях. Туннель и блокировка при сбое выключены. VK всегда использует TUN." :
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
  profile.sources?.forEach((item,index)=>sel.add(new Option(item.name,index)));
  if (current && profile.sources?.[Number(current)]) sel.value=current;
  $("deleteSource").hidden=sel.value==="";
  $("refreshSource").hidden=sel.value==="" || !profile.sources[Number(sel.value)].refresh;
}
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
run(()=>api("view"),"Открываем панель…");
setInterval(()=>{if (!document.hidden) refresh(false);},1000);
document.addEventListener("visibilitychange",()=>{if (!document.hidden) refresh();});
