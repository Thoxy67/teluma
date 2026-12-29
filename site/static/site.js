"use strict";
// Parallax: data-speed: falls behind the page (the sky); data-drift: moves around its place; data-slide: goes sideways.
(() => {
  const calm = matchMedia("(prefers-reduced-motion: reduce)");
  const all = [...document.querySelectorAll("[data-speed],[data-drift],[data-slide]")].map(e => ({ e, d: e.dataset, box: e.parentElement }));
  let asked = false;
  const move = () => {
    asked = false;
    const h = innerHeight, small = innerWidth < 760 ? .5 : 1;
    const at = all.map(o => o.box.getBoundingClientRect()); // read everything, then write
    all.forEach(({ e, d }, i) => {
      const r = at[i];
      if (calm.matches) { e.style.transform = ""; return; }
      if (r.bottom < -h * .5 || r.top > h * 1.5) return;
      if (d.speed) return void (e.style.transform = `translate3d(0,${(scrollY * d.speed).toFixed(1)}px,0)`);
      const away = d.drift && e.closest(".hero") ? -scrollY : r.top + r.height / 2 - h / 2; // from the middle of the screen
      e.style.transform = d.slide ? `translate3d(${(away * d.slide).toFixed(1)}px,0,0)` : `translate3d(0,${(-away * d.drift * small).toFixed(1)}px,0)`;
    });
  };
  const ask = () => { if (!asked) { asked = true; requestAnimationFrame(move); } };
  addEventListener("scroll", ask, { passive: true }); addEventListener("resize", ask); calm.addEventListener("change", ask); move();

  // The links of the latest release, which may be newer than this page.
  fetch("/latest.json").then(r => r.ok ? r.json() : null).then(r => {
    const v = r && /^v(\d+(\.\d+)+)$/.exec(r.tag_name);
    if (!v) return;
    document.querySelectorAll("[data-apk]").forEach(a => {
      const n = `Teluma-${v[1]}-${a.dataset.apk}.apk`;
      if (r.assets.some(x => x.name === n)) a.href = `https://git.thoxy.xyz/thoxy/teluma/releases/download/${v[0]}/${n}`;
    });
    document.getElementById("tag").textContent = v[1];
  }).catch(() => {});
})();
