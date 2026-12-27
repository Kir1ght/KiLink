"use strict";
const $ = id => document.getElementById(id);
const key = location.hash.slice(1) || sessionStorage.getItem("panel");
if (key) sessionStorage.setItem("panel", key);
history.replaceState(null, "", "/");
const names = {auto:"Авто", direct:"Прямой", vk:"VK Звонки"};
let profile = {}, service = {}, mode = "auto", pending = false, busy = false, polling = false;
let bootChanged = false, chosen = false, messageTimer;
for (let i=0; i<26; i++) {
  const curve = document.createElementNS("http://www.w3.org/2000/svg", "path");
  curve.setAttribute("d", `M0 ${310-i*4} C 220 ${310-i*15}, 375 ${-210+i*22}, 680 ${-10+i*8}`);
  $("curves").append(curve);
}

function message(text, error=false, hold=false) {
  clearTimeout(messageTimer);
  $("notice").textContent = text;
  $("notice").classList.toggle("error",error);
  $("notice").hidden = !text;
  if (!hold) messageTimer = setTimeout(()=> $("notice").hidden = true, error ? 8500 : 4400);
}
async function api(action, fields={}) {
  if (!key) throw Error("Откройте панель командой kilink из терминала.");
  let result;
  try {
    const response = await fetch("/api", {method:"POST", cache:"no-store",
      headers:{"Content-Type":"application/json","X-KiLink":key},body:JSON.stringify({action,...fields})});
    if (!response.ok) throw Error();
    result = await response.json();
  } catch {
    throw Error("Панель недоступна. Откройте её заново командой kilink.");
  }
  if (result.error) throw Error(result.error);
  if (result.profile) profile = result.profile;
  return result;
}
function renderStatus() {
  const active = service.active;
  const online = active && ["online","vk"].includes(service.phase);
  const states = {online:"VPN подключён",vk:"Туннель VK запущен",starting:"Подключение…",
    retry:"Переподключение…",auth:"VK отклонил вход"};
  document.body.classList.toggle("running", !!active);
  document.body.classList.toggle("connected", !!online);
  $("state").textContent = active ? (states[service.phase] || "Служба запущена") :
    service.state === "failed" ? "Ошибка запуска" : "VPN отключён";
  $("phase").textContent = online ? "Служба работает" : active ? "VPN активен" : "Обычная сеть";
  const running = profile.loaded && !profile.dirty && (service.manual ? profile.mode : profile.boot);
  $("subtitle").textContent = active ?
    service.phase === "auth" ? "Отключите VPN и проверьте аккаунт и лимиты VK." :
    (names[running] ? names[running]+" · " : "")+"Закрытие вкладки не прервёт работу VPN." :
    "Выберите режим и нажмите «Подключить».";
  $("power").disabled = !service.state;
  $("power").querySelector("span").textContent = active ? "Отключить" : "Подключить";
  $("save").disabled = !!active;
  $("hint").textContent = active ? "Чтобы сохранить изменения, отключите VPN." :
    "Если sudo запросит пароль, введите его в терминале KiLink.";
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
  document.querySelectorAll("[data-mode]").forEach(el=>el.setAttribute("aria-pressed",el.dataset.mode===mode));
  $("xray").hidden=mode==="vk";
  $("vk").hidden=mode!=="vk";
  $("explain").textContent=mode==="auto" ? "Начнём с выбранного сервера. При сбое KiLink попробует следующий." :
    "Используется один сервер. При обрыве KiLink подключится к нему снова.";
  $("count").textContent = profile.loaded ? `${profile.nodes.length} / 64` : "Профиль закрыт";
  const list=$("nodes");
  list.replaceChildren();
  if (!profile.nodes?.length) {
    const empty=document.createElement("p");
    empty.textContent=profile.loaded ? "Добавьте сервер или подписку." : "Откройте профиль или вставьте новую ссылку.";
    list.append(empty);
  }
  profile.nodes?.forEach((item,index)=>{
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
async function refresh() {
  if (busy || polling) return;
  polling=true;
  try {
    const result=await api("status");
    if (busy) return;
    service=result.service;
    renderStatus();
  } catch(e) {
    $("power").disabled=true;
    $("state").textContent="Нет связи с панелью";
    message(e.message,true,true);
  } finally {polling=false;}
}
async function run(work, progress="Подтвердите sudo в терминале, если появится запрос пароля.") {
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
  const result=await api(isVK?"participant":"import",{text:input.value.trim()});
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
    else if (first && start && !chosen) return {message:"Проверьте сохранённый режим и нажмите «Подключить»."};
    const result=await api(start?"start":"save",{mode,boot:$("boot").value,enabled:$("enabled").checked});
    pending=chosen=bootChanged=false;
    return result;
  });
}
document.querySelectorAll("[data-mode]").forEach(el=>{
  el.onclick=()=>{mode=el.dataset.mode;pending=chosen=true;render();};
});
$("load").onclick=()=>run(async()=>{
  const result=await api("load");
  pending=chosen=bootChanged=false;
  for (const id of ["link","xlink","address","password","hashes"]) $(id).value="";
  return result;
});
$("enabled").onchange=$("boot").onchange=()=>{bootChanged=pending=true;render();};
$("save").onclick=()=>save(false);
$("power").onclick=()=>service.active ? run(()=>api("stop")) : save(true);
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
render();
run(()=>api("view"),"Открываем панель…");
setInterval(()=>{if (!document.hidden) refresh();},4000);
