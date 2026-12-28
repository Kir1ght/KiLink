"use strict";
const $ = id => document.getElementById(id);
let key = location.hash.slice(1);
sessionStorage.removeItem("panel");
history.replaceState(null, "", "/");
const names = {auto:"Auto", direct:"Direct", vk:"VK Calls"};
let profile = {}, service = {}, mode = "auto", pending = false, busy = false, polling = false;
let bootChanged = false, chosen = false, messageTimer, disconnected = false;
let ruleMode="simple", rulesChanged=false;
const toggles=["ru","ads","lan"], lists=["proxy","direct","block"];
let previous=null, samples=[], nextStatus=0, phaseTimer, connectionTask="";
let generation=0, testIndex, canMeasure=false;
const live=()=>service.active && ["online","vk","proxy"].includes(service.phase);
const waiting=()=>service.active && !live() && service.phase!=="auth";
const mbps=n=>n.toLocaleString("ru-RU",{maximumFractionDigits:2})+" Мбит/с";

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
function ruRules() {
  return {format:"kilink-ru-1",ip:$("ruIp").checked,lan:$("ruLan").checked,
    proxy:$("ruProxy").value,direct:$("ruDirect").value};
}
function setRuRules(rules) {
  $("ruIp").checked=rules.ip;
  $("ruLan").checked=rules.lan;
  $("ruProxy").value=rules.proxy;
  $("ruDirect").value=rules.direct;
}
function routing() {
  const cfg={mode:ruleMode,fallback:$("fallback").value,simpleRu:$("simpleRu").checked,ruRules:ruRules()};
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
    $("simpleRu").checked=cfg.simpleRu ?? !!cfg.ru;
    setRuRules(cfg.ruRules || {ip:!cfg.ru,lan:cfg.ru ? !!cfg.lan : true,proxy:"",direct:""});
    $("fallback").value=cfg.fallback || "proxy";
    for (const id of toggles) $(id).checked=!!cfg[id];
    for (const id of lists) $(id).value=cfg[id] || "";
  }
  document.querySelectorAll("[data-rules]").forEach(el=>el.setAttribute("aria-pressed",el.dataset.rules===ruleMode));
  $("manualRules").hidden=ruleMode!=="normal";
  $("simpleRules").hidden=ruleMode!=="simple";
  $("normalRu").hidden=ruleMode!=="normal";
  $("ruOptions").hidden=!$("simpleRu").checked;
  $("ruExport").disabled=!$("simpleRu").checked;
  const ruActive=ruleMode==="simple" && $("simpleRu").checked;
  $("baseLan").hidden=ruActive;
  const selective=ruleMode==="normal" && $("fallback").value==="direct";
  $("exposure").hidden=!(selective || ruActive || $("lan").checked ||
    (ruleMode==="normal" && ($("ru").checked || $("direct").value.trim())));
  $("policyInfo").textContent=(ruleMode==="simple" && lists.some(id=>$(id).value.trim()) ?
    "Списки обычного режима сейчас выключены. " : "")+
    (selective ? "Без совпадения трафик идёт напрямую, в том числе при скрытом имени сайта. " : "Остальной трафик — через VPN. ")+(mode==="vk" ?
      "VK: домен должен быть виден при выборе пути. IPv6 заблокирован." :
      "Скрытые имена сайтов могут не распознаться.");
}
// The portrait and colour reflect confirmed service state, including reconnects.
let faceFrame=0, faceTarget=0, faceAnimation=0, manualStop=false;
const lastFrame=24, frameMs=40;
const reducedMotion=matchMedia("(prefers-reduced-motion: reduce)");
function portrait(online) {
  const target=online ? lastFrame : 0;
  if (target===faceTarget) return;
  faceTarget=target;
  cancelAnimationFrame(faceAnimation);
  const start=performance.now(), from=faceFrame;
  const animate=online || manualStop;
  function draw(now) {
    const step=Math.min(Math.abs(target-from),Math.max(0,Math.round((now-start)/frameMs)));
    const next=animate && !reducedMotion.matches ? from+Math.sign(target-from)*step : target;
    if (faceFrame!==next) {
      faceFrame=next;
      const position=`${faceFrame%5*25}% ${Math.floor(faceFrame/5)*25}%`;
      $("portrait").style.backgroundPosition=position;
      const root=document.documentElement.style;
      root.setProperty("--portrait-position",position);
      root.setProperty("--smile",`${100*faceFrame/lastFrame}%`);
    }
    if (faceFrame!==target) faceAnimation=requestAnimationFrame(draw);
  }
  draw(start);
}

function message(text, error=false, hold=false) {
  clearTimeout(messageTimer);
  const dialog=document.querySelector("dialog[open]");
  (dialog||document.body).append($("notice"));
  $("notice").textContent = text;
  $("notice").classList.toggle("error",error);
  $("notice").hidden = !text;
  if (!hold) messageTimer = setTimeout(()=> $("notice").hidden = true, error ? 8500 : 4400);
}
async function openSession() {
  const response=await fetch("/session", {method:"POST",cache:"no-store",signal:AbortSignal.timeout(6000),
    headers:{"Content-Type":"application/json","X-KiLink":"open"}});
  if (!response.ok) return false;
  key=await response.text();
  return true;
}
async function api(action, fields={}) {
  let result;
  try {
    if (!key && !await openSession()) throw Error();
    const response = await fetch("/api", {method:"POST", cache:"no-store",
      signal:["traffic","status","phase"].includes(action) ? AbortSignal.timeout(12000) : undefined,
      headers:{"Content-Type":"application/json","X-KiLink":key},body:JSON.stringify({action,...fields})});
    if (response.status===403 && await openSession()) {
      // The service lost its in-memory edits. Reload the profile instead of replaying commands.
      location.reload();
      throw Error();
    }
    if (!response.ok) throw Error();
    result = await response.json();
  } catch {
    throw Error("Проверяем связь с панелью. Если она не восстановится, выполните systemctl --user restart kilink-panel.service.");
  }
  if (result.error==="Неизвестная команда.") throw Error("После обновления выполните kilink --close-panel, затем kilink.");
  if (result.error) throw Error(result.error);
  if (result.profile) {
    profile = result.profile;
    for (const field of ["nodes","titles","sources","groups","scores","rates"]) {
      if (!Array.isArray(profile[field])) profile[field]=[];
    }
  }
  return result;
}
function renderStatus() {
  const active = service.active;
  const online = live();
  const states = {proxy:"Прокси подключён",online:"VPN подключён",vk:"Туннель VK запущен",starting:"Подключение…",
    selecting:"Выбор сервера…",retry:"Переподключение…",auth:"VK отклонил вход"};
  document.body.classList.toggle("running", !!active);
  document.body.classList.toggle("connected", !!online);
  document.body.classList.toggle("waiting", !!connectionTask || !!waiting());
  portrait(online);
  if (!active) manualStop=false;
  const state=active ? (states[service.phase] || "Запуск службы…") :
    service.state === "failed" ? "Ошибка запуска" : "VPN отключён";
  $("state").textContent = connectionTask || state;
  let note="";
  if (service.phase==="auth") note="Отключите VPN и проверьте аккаунт и лимиты VK.";
  else if (active && (pending || profile.dirty)) note="Новые настройки и выбранный сервер применятся при следующем подключении.";
  else if (service.phase==="proxy" || (!active && mode!=="vk" && $("capture").value==="proxy"))
    note="Только локальный прокси · приложения без прокси выходят напрямую.";
  else if (ruleMode==="normal" && $("fallback").value==="direct")
    note="VPN только для выбранных адресов. Остальной трафик идёт напрямую.";
  $("subtitle").textContent=note;
  $("subtitle").hidden=!note;
  $("power").disabled=$("face").disabled=!service.state || !!connectionTask;
  $("systemProxy").disabled = !service.desktop && service.phase!=="proxy";
  $("systemProxy").textContent = service.desktop ? "Вернуть прежний прокси" : "Включить системный прокси";
  $("access").textContent = service.access ? "Отозвать разрешение" : "Разрешить для моего пользователя";
  const actual=active && Number.isInteger(service.node) && !profile.dirty;
  const index=actual ? service.node : profile.selected;
  const currentMode=active && profile.loaded && !profile.dirty ? (service.manual ? profile.mode : profile.boot) : mode;
  let name=currentMode==="vk" ? profile.peer || "Добавьте ссылку участника" :
    profile.nodes?.[index] ? nodeName(index) : profile.loaded ? "Добавьте сервер или подписку" : "Профиль закрыт";
  if (active && profile.dirty) name="Изменения не применены";
  if (active && service.phase==="selecting") name="Проверяем задержку и доступ через VPN";
  const timing=actual && service.tcp ? ` · TCP ${service.tcp} мс` :
    actual && service.latency ? ` · HTTPS ${service.latency} мс` : "";
  $("current").textContent = (names[currentMode] || "KiLink")+" · "+name+timing;
  $("current").title=$("current").textContent+
    (actual && service.tcp && service.latency ? ` · HTTPS через сервер ${service.latency} мс` : "");
  const tun=active && service.phase!=="proxy";
  $("measure").disabled=!!tun || !canMeasure;
  $("measure").title=tun ? "Для прямого замера остановите туннель KiLink" : "Проверить TCP напрямую до серверов";
  const usable=$("nodes").querySelector(".selectNode.selected:enabled");
  $("speed").disabled=!!active || !usable;
  $("speed").title=active ? "Отключите VPN перед отдельным тестом сервера" :
    usable ? "Скорость загрузки через выбранный сервер" : "Сначала выберите сервер в списке";
  $("face").setAttribute("aria-label",active?"Отключить":"Подключить");
  const previousRow=$("nodes").querySelector(".live");
  const liveRow=actual && online ? $("nodes").querySelector(`[data-index="${service.node}"]`) : null;
  if (previousRow!==liveRow) {
    previousRow?.classList.remove("live");
    liveRow?.classList.add("live");
  }
  $("action").textContent = active ? "Отключить" : "Подключить";
  $("save").disabled = !!active || !(pending || profile.dirty);
  $("hint").textContent = active ? "Для сохранения изменений отключите VPN." :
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
    rows.push({index,title,item,ms,rate:profile.rates?.[index],disabled:source?.enabled===false});
  });
  if ($("order").value==="name") rows.sort((a,b)=>a.title.localeCompare(b.title,"ru",{numeric:true}));
  const score=row=>row.ms>0 ? row.ms : Infinity;
  if ($("order").value==="speed") rows.sort((a,b)=>score(a)-score(b));
  if ($("order").value==="rate") rows.sort((a,b)=>(b.rate||0)-(a.rate||0));
  return rows;
}
function icon(name) {
  const ns="http://www.w3.org/2000/svg";
  const svg=document.createElementNS(ns,"svg"), use=document.createElementNS(ns,"use");
  svg.classList.add("icon");
  svg.setAttribute("aria-hidden","true");
  use.setAttribute("href","#i-"+name);
  svg.append(use);
  return svg;
}
function label(text,cls) {
  const span=document.createElement("span");
  span.className=cls;
  span.textContent=text;
  return span;
}
function serverRow({item,index,title,ms,rate,disabled}) {
  const row=document.createElement("div");
  row.className="node";
  row.dataset.index=index;
  const selected=index===profile.selected;
  const node=button("",title+" · "+item,()=>edit("select",{index}));
  node.disabled=disabled;
  node.className="selectNode";
  node.setAttribute("aria-pressed",selected);
  const fields=item.split(" · "), address=fields.pop();
  const source=profile.sources[profile.groups[index]];
  const name=label("","nodeName"), caption=label("","truncate");
  const bold=document.createElement("b"), detail=document.createElement("small");
  bold.textContent=title;
  detail.textContent=address+(source && !$("group").value ? " · "+source.name : "");
  const titleLine=label("","titleLine");
  titleLine.append(bold,label("В сети","liveLabel"));
  caption.append(titleLine,detail);
  name.append(caption);
  const protocol=label(fields.shift(),"proto");
  const transport=document.createElement("small");
  transport.textContent=fields.join(" · ");
  protocol.append(transport);
  const delay=label(ms==null?"—":ms>0?`${ms} мс`:"Нет ответа","reading"+(ms>0?" delay":""));
  const result=label(rate ? mbps(rate) : "—","reading"+(rate?" measured":""));
  node.append(name,protocol,delay,result);
  node.classList.toggle("selected",selected);
  const remove=button("","Удалить сервер",()=>{
    if (confirm(`Удалить «${title}»?`)) edit("remove",{index});
  });
  remove.setAttribute("aria-label","Удалить "+title);
  remove.append(icon("trash"));
  remove.className="remove";
  row.append(node,remove);
  return row;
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
  $("vkGrid").hidden=mode!=="vk";
  $("add").hidden=mode==="vk";
  $("heading").textContent=mode==="vk" ? names.vk : "Серверы";
  $("explain").textContent=mode==="auto" ? "Auto: до 12 серверов профиля. Задержка TCP — напрямую, проверка HTTPS — через сервер. Повторный выбор только при обрыве." :
    "Direct всегда подключается к выбранному серверу.";
  const rows=visibleNodes();
  $("count").textContent=profile.loaded && mode!=="vk" ? `${rows.length} из ${profile.nodes.length}` : "";
  canMeasure=rows.some(row=>!row.disabled && !row.item.startsWith("HYSTERIA"));
  const list=$("nodes");
  const before=list.scrollTop;
  list.replaceChildren(...rows.map(serverRow));
  list.scrollTop=before;
  if (!rows.length) {
    const empty=label("","empty");
    const text=!profile.loaded ? "Откройте сохранённый профиль или добавьте подписку." :
      profile.nodes.length ? "Нет совпадений. Проверьте поиск и активные подписки." : "Добавьте сервер или подписку.";
    empty.append(icon("stack"),label(text,""));
    if (!profile.loaded) empty.append(button("Открыть профиль","Загрузить сохранённые серверы",()=>$("load").click()));
    else if (!profile.nodes.length) empty.append(button("Добавить подписку","Импорт",()=>$("add").click()));
    list.append(empty);
  }
  $("participant").hidden=!profile.peer;
  $("peer").textContent=profile.peer || "";
  $("source").textContent=profile.calls ? "Данные звонков сохранены" : profile.linked ?
    "Доступ из ссылки" : profile.account && !profile.expired ? "Через ваш аккаунт VK" : "Для этой ссылки войдите в VK";
  $("account").textContent=profile.account ? `VK ID ${profile.account}${profile.expired?" · Войдите заново":""}` :
    "Для ссылок с данными звонков вход не требуется.";
  $("logout").hidden=!profile.account;
  if (profile.client && !$("client").value) $("client").value=profile.client;
  renderStatus();
  syncChoices();
}
// Poll only the tiny status file while Xray/VK is warming up. Ignore stale replies across actions.
function schedulePhase() {
  clearTimeout(phaseTimer);
  if (!waiting() || document.hidden || busy) return;
  phaseTimer=setTimeout(async()=>{
    const token=generation;
    if (busy || document.hidden || !waiting()) return;
    try {
      const {session}=await api("phase");
      if (token!==generation || !waiting() || !session) return;
      service={...service,...session};
      renderStatus();
    } catch {nextStatus=0;}
    if (token===generation) schedulePhase();
  },service.phase==="retry"?600:160);
}
async function refresh(force=true) {
  if (busy || (polling && !force)) return;
  const full=force || performance.now()>=nextStatus;
  if (!full && !service.active) return;
  const token=++generation;
  polling=true;
  try {
    const result=await api(full?"status":"traffic");
    if (token!==generation || busy) return;
    if (disconnected) {
      disconnected=false;
      message("");
    }
    traffic(result.traffic);
    if (full) {
      nextStatus=performance.now()+(waiting()?900:3800);
      service=result.service;
    } else if (result.session) service={...service,...result.session};
    connectionTask="";
    renderStatus();
    schedulePhase();
  } catch(e) {
    if (token!==generation) return;
    nextStatus=0;
    connectionTask="";
    disconnected=true;
    // A missed poll is not a confirmed VPN disconnection.
    $("state").textContent="Нет связи с панелью";
    $("power").disabled=$("face").disabled=true;
    message(e.message,true,true);
  } finally {polling=false;}
}
async function run(work, progress="Выполняем…") {
  if (busy) return;
  busy=true;
  generation++;
  clearTimeout(phaseTimer);
  document.body.classList.add("busy");
  const targets=document.querySelectorAll("main,header,dialog[open]");
  targets.forEach(el=>el.inert=true);
  message(progress,false,true);
  try {
    const result=await work();
    message(result?.message || "");
  } catch(e) {message(e.message,true);}
  finally {
    busy=false;
    document.body.classList.remove("busy");
    targets.forEach(el=>el.inert=false);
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
    $("importBox").close();
    reportImport("",false);
    $("responseFormat").value="auto";
    $("sourceName").value=$("search").value="";
    showGroups();
    if (profile.sources.length) $("group").value=String(profile.sources.length-1);
    else return {message:"Работает старая панель. Сохраните изменения и заново откройте KiLink после обновления."};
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
  el.style.color=error?"var(--warning)":"var(--accent)";
}
$("xlink").oninput=()=>reportImport("");
function save(start) {
  return run(async()=>{
    const first=!profile.loaded;
    await unlock();
    if (mode==="vk" && $("link").value.trim()) await paste();
    if (first && start && (!chosen || (mode!=="vk" && !networkChanged && profile.network?.capture==="proxy")))
      return {message:"Проверьте сохранённый режим и нажмите «Подключить»."};
    const result=await api(start?"start":"save",{mode,boot:$("boot").value,enabled:$("enabled").checked,
      network:networkChanged ? network() : profile.network, routing:rulesChanged ? routing() : profile.routing});
    pending=chosen=bootChanged=rulesChanged=networkChanged=false;
    reportImport("");
    return start ? {} : result;
  },start?"":"Сохраняем…");
}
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
for (const id of [...toggles,...lists,"fallback","simpleRu","ruIp","ruLan","ruProxy","ruDirect"]) $(id).oninput=changeRules;
$("ruImport").onclick=()=>$("ruFile").click();
$("ruFile").onchange=()=>{
  const file=$("ruFile").files[0];
  $("ruFile").value="";
  if (!file) return;
  run(async()=>{
    if (file.size>131072) throw Error("Максимум 128 КиБ.");
    let data;
    try { data=new TextDecoder("utf-8",{fatal:true}).decode(await file.arrayBuffer()); }
    catch { throw Error("Не удалось прочитать JSON. Правила не изменены."); }
    const result=await api("validateRu",{document:data});
    setRuRules(result.rules);
    $("simpleRu").checked=true;
    changeRules();
    return {message:"Проверьте правила RU и нажмите «Сохранить»."};
  });
};
$("ruExport").onclick=()=>run(async()=>{
  const result=await api("validateRu",{rules:ruRules()});
  const link=document.createElement("a");
  link.href=URL.createObjectURL(new Blob([JSON.stringify(result.rules,null,2)],{type:"application/json"}));
  link.download="KiLink-RU.json";
  link.click();
  setTimeout(()=>URL.revokeObjectURL(link.href),30000);
});
document.querySelectorAll("[data-rules]").forEach(el=>{
  el.onclick=()=>{ruleMode=el.dataset.rules;changeRules();};
});
$("enabled").onchange=$("boot").onchange=()=>{bootChanged=pending=true;render();};
$("save").onclick=()=>save(false);
$("power").onclick=$("face").onclick=()=>{
  if (busy) return;
  if (!service.active && mode!=="vk" && profile.loaded && !profile.nodes.length) return $("add").click();
  connectionTask=service.active ? "Отключение…" : "Подключение…";
  renderStatus();
  if (!service.active) return save(true);
  run(async()=>{
    await api("stop");
    manualStop=true;
  },"");
};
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
  const groups=$("groups");
  const scroll=groups.scrollTop;
  const counts=new Map();
  for (const id of profile.groups||[]) counts.set(id,(counts.get(id)||0)+1);
  const total=(profile.groups||[]).filter(g=>profile.sources[g]?.enabled!==false).length;
  groups.replaceChildren(...[...sel.options].map(opt=>{
    const el=button("",opt.text,()=>chooseGroup(opt.value));
    const count=document.createElement("small");
    count.textContent=opt.value==="" ? total : counts.get(Number(opt.value))||0;
    el.append(icon(opt.value===""?"stack":"folder"),label(opt.text,"truncate"),count);
    el.setAttribute("aria-pressed",opt.value===sel.value);
    return el;
  }));
  groups.scrollTop=scroll;
  const source=sel.value!=="" && profile.sources?.[Number(sel.value)];
  $("feed").hidden=!source;
  if (!source) return;
  $("feedTitle").textContent=source.name;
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
    message(`Замеряем TCP напрямую: ${i} из ${indices.length}…`,false,true);
    await api("measure",{indices:indices.slice(i,i+8)});
  }
  return {message:"Задержка TCP до серверов измерена без туннеля KiLink. Доступ через VPN не проверялся."};
});
for (const [id,option] of [["useSource","enabled"],["autoSource","auto"]]) {
  $(id).onchange=()=>edit("configureSource",{group:$("group").value,option,value:$(id).checked});
}
$("restoreSource").onclick=()=>{
  if (confirm("Вернуть предыдущую копию подписки и приостановить автообновление?"))
    edit("restoreSource",{group:$("group").value});
};
function chooseGroup(value) {
  $("group").value=value;
  $("nodes").scrollTop=0;
  $("search").value="";
  render();
  if (value!=="" && profile.sources[value].enabled!==false && String(profile.groups[profile.selected])!==value) {
    const index=profile.groups.indexOf(Number(value));
    if (index>=0) edit("select",{index});
  }
}
$("search").oninput=render;
$("group").onchange=()=>chooseGroup($("group").value);
$("speed").onclick=()=>{
  testIndex=profile.selected;
  $("testNode").textContent=nodeName(testIndex);
  $("speedBox").showModal();
};
$("testSpeed").onclick=()=>{
  $("speedBox").close();
  run(async()=>{
    const result=await api("speed",{index:testIndex});
    return {message:`${nodeName(testIndex)} · ${mbps(result.rate)}`};
  },"Измеряем скорость загрузки через выбранный сервер…");
};
$("refreshSource").onclick=()=>edit("refreshSource",{group:$("group").value});
$("deleteSource").onclick=()=>{
  if (!confirm("Удалить этот профиль вместе с серверами?")) return;
  const group=$("group").value;
  $("group").value="";
  $("feedBox").close();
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
$("manage").onclick=()=>$("feedBox").showModal();
$("add").onclick=()=>$("importBox").showModal();
document.querySelectorAll("[data-close]").forEach(el=>{el.onclick=()=>el.closest("dialog").close();});
document.querySelectorAll("dialog").forEach(el=>{
  el.oncancel=e=>{if (busy) e.preventDefault();};
  el.onclose=()=>{if (el.contains($("notice"))) message("");};
});
tab("home");
render();
run(async()=>{
  await api("view");
  return renew();
},"Открываем панель…");
setInterval(()=>{if (!document.hidden) refresh(false);},1000);
document.addEventListener("visibilitychange",()=>{if (!document.hidden) refresh();});
window.addEventListener("pageshow",event=>{if (event.persisted) refresh();});
