"use strict";
// Keep the select as the source of truth. Browsers without popovers retain their native picker.
const syncChoices = (() => {
  const refreshers = [];
  let current;
  function enhance(select) {
    const label = select.labels[0];
    const name = select.getAttribute("aria-label") || label?.firstChild?.textContent.trim();
    const trigger = document.createElement("button");
    trigger.type = "button";
    trigger.id = select.id + "Choice";
    trigger.className = "choice";
    trigger.setAttribute("role","combobox");
    trigger.setAttribute("aria-label",name);
    trigger.setAttribute("aria-expanded","false");
    const value = document.createElement("span");
    trigger.append(value);
    const list = document.createElement("div");
    list.id = select.id + "Options";
    list.className = "choices";
    list.popover = "manual";
    list.setAttribute("role","listbox");
    list.setAttribute("aria-label",name);
    trigger.setAttribute("aria-controls", list.id);
    select.hidden=true;
    select.after(trigger);
    if (label) label.htmlFor=trigger.id;
    (select.closest("dialog") || document.body).append(list);
    let index=-1, prefix="", typed=0;
    const isOpen=()=>list.matches(":popover-open");
    function sync() {
      const text=select.selectedOptions[0]?.text || "";
      if (value.textContent!==text) value.textContent=text;
      trigger.title=text;
      trigger.disabled=select.disabled;
      if (select.disabled && isOpen()) close();
    }
    function close() {
      if (isOpen()) list.hidePopover();
      trigger.setAttribute("aria-expanded","false");
      trigger.removeAttribute("aria-activedescendant");
      current=null;
      prefix="";
    }
    function highlight(next) {
      if (!list.children[next]) return;
      list.children[index]?.classList.remove("cursor");
      index=next;
      const row=list.children[index];
      row.classList.add("cursor");
      trigger.setAttribute("aria-activedescendant",row.id);
      if (row.offsetTop < list.scrollTop) list.scrollTop=row.offsetTop;
      else if (row.offsetTop+row.offsetHeight>list.scrollTop+list.clientHeight)
        list.scrollTop=row.offsetTop+row.offsetHeight-list.clientHeight;
    }
    function pick(i) {
      close();
      trigger.focus({preventScroll:true});
      if (i===select.selectedIndex || !select.options[i]) return;
      select.selectedIndex=i;
      sync();
      for (const event of ["input","change"]) select.dispatchEvent(new Event(event,{bubbles:true}));
    }
    function open() {
      if (!select.options.length || select.disabled) return;
      current?.close();
      list.replaceChildren(...Array.from(select.options,(option,i)=>{
        const row=document.createElement("div");
        row.id=`${list.id}-${i}`;
        row.setAttribute("role","option");
        row.setAttribute("aria-selected",option.selected);
        row.textContent=option.text;
        row.onclick=()=>pick(i);
        return row;
      }));
      const box=trigger.getBoundingClientRect(), gap=6;
      current={trigger,list,close,box,width:innerWidth,height:innerHeight};
      const width=Math.min(innerWidth-16,Math.max(box.width,190));
      const above=box.top-gap-8, below=innerHeight-box.bottom-gap-8;
      const up=below<Math.min(300,select.length*42+16) && above>below;
      Object.assign(list.style,{width:`${width}px`,maxHeight:`${Math.max(52, Math.min(300,up?above:below))}px`,
        left:`${Math.max(8,Math.min(box.left,innerWidth-width-8))}px`,
        top:up?"auto":`${box.bottom+gap}px`,bottom:up?`${innerHeight-box.top+gap}px`:"auto"});
      list.showPopover();
      trigger.setAttribute("aria-expanded","true");
      highlight(Math.max(select.selectedIndex,0));
    }
    trigger.onclick=()=>isOpen()?close():open();
    trigger.onblur=()=>{if (isOpen()) close();};
    list.onmousedown=e=>e.preventDefault();
    trigger.onkeydown=e=>{
      if (e.altKey || e.ctrlKey || e.metaKey) return;
      const key=e.key;
      if (key==="Tab") {if (isOpen()) close(); return;}
      if (key==="Escape" && isOpen()) {
        e.preventDefault();
        e.stopPropagation();
        close();
        return;
      }
      if (key==="Enter" || key===" ") {
        e.preventDefault();
        if (isOpen()) pick(index); else open();
        return;
      }
      if (!["ArrowDown","ArrowUp","Home","End"].includes(key) && key.length!==1) return;
      e.preventDefault();
      if (!isOpen()) open();
      if (key==="Home") highlight(0);
      else if (key==="End") highlight(select.length-1);
      else if (key==="ArrowDown") highlight(index+1);
      else if (key==="ArrowUp") highlight(index-1);
      else {
        prefix=(e.timeStamp-typed<800?prefix:"")+key.toLowerCase();
        typed=e.timeStamp;
        highlight(Array.from(select.options).findIndex(opt=>opt.text.toLowerCase().startsWith(prefix)));
      }
    };
    select.addEventListener("change",sync);
    new MutationObserver(sync).observe(select,{childList:true,attributes:true,attributeFilter:["disabled"]});
    select.closest("dialog")?.addEventListener("close",()=>{if(current?.list===list) close();});
    refreshers.push(sync);
    sync();
  }
  if (HTMLElement.prototype.showPopover) document.querySelectorAll("select").forEach(enhance);
  const outside=e=>{
    if (current && !current.trigger.contains(e.target) && !current.list.contains(e.target)) current.close();
  };
  document.addEventListener("pointerdown",outside,true);
  document.addEventListener("focusin",outside);
  // Browsers can deliver scroll/resize events queued before the menu opened.
  function closeIfMoved() {
    if (!current) return;
    const {trigger,box,width,height}=current;
    const rect=trigger.getBoundingClientRect();
    if (innerWidth!==width || innerHeight!==height || rect.top!==box.top ||
        rect.left!==box.left || rect.width!==box.width || rect.height!==box.height) current.close();
  }
  document.addEventListener("scroll",e=>{if(current && e.target!==current.list) closeIfMoved();},true);
  window.addEventListener("resize",closeIfMoved);
  return ()=>refreshers.forEach(sync=>sync());
})();
window.syncChoices=syncChoices;
