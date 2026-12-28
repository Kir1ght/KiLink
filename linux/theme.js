"use strict";
// This module owns only presentation. Never copy a profile or the session key to localStorage.
(() => {
  const root = document.documentElement;
  const system = matchMedia("(prefers-color-scheme: dark)");
  const axes = {
    brightness:["system","light","dark","amoled"],
    palette:["kiri","lilac","rose","mint","blue","monet"],
    material:["material","glass","soft"]
  };
  const storage = "appearance";
  function read() {
    let data;
    try {
      const saved = localStorage.getItem(storage);
      data = axes.brightness.includes(saved) ? {brightness:saved} : JSON.parse(saved);
    } catch { data = null; }
    const result = {};
    for (const [axis, allowed] of Object.entries(axes)) {
      result[axis] = allowed.includes(data?.[axis]) ? data[axis] : allowed[0];
    }
    return result;
  }
  let choice = read();
  function apply() {
    const mode = choice.brightness === "system" ? (system.matches ? "dark" : "light") : choice.brightness;
    root.dataset.brightness = mode;
    root.dataset.material = choice.material;
    root.dataset.palette = choice.palette;
    root.classList.toggle("light", mode === "light");
    const color = getComputedStyle(root).getPropertyValue("--canvas").trim();
    document.getElementById("themeColor").content = color;
    const shortcut = document.getElementById("theme");
    if (!shortcut) return;
    shortcut.textContent = mode === "light" ? "☾" : "☼";
    for (const axis of Object.keys(axes)) document.getElementById(axis).value = choice[axis];
    window.syncChoices?.();
    const title = axis => document.getElementById(axis).selectedOptions[0].textContent;
    document.getElementById("sampleText").textContent = `${title("palette")} · ${title("material")}`;
    document.getElementById("paletteHint").textContent = choice.palette === "kiri" ?
      "Цвет следует за улыбкой" : "Постоянный цвет";
  }
  function change(axis, value) {
    if (!axes[axis].includes(value)) return;
    choice[axis] = value;
    apply();
    try { localStorage.setItem(storage, JSON.stringify(choice)); } catch { /* private session */ }
  }
  apply();
  system.addEventListener("change", apply);
  window.addEventListener("storage", event => {
    if (event.key === storage || event.key === null) { choice = read(); apply(); }
  });
  document.addEventListener("DOMContentLoaded", () => {
    apply();
    for (const axis of Object.keys(axes)) {
      document.getElementById(axis).onchange = event => change(axis, event.target.value);
    }
    document.getElementById("theme").onclick = () => change("brightness",
      root.dataset.brightness === "light" ? "dark" : "light");
  });
})();
