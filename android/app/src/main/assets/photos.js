// Lo ejecuta PhotoCollector dentro de la web abierta, cada poco. Devuelve las fotos nuevas desde la vez
// anterior: urls, de la mejor a la peor; other, otras versiones de la misma foto; thumb, la que ya se ve; w y h, en píxeles.
(scroll => {
  const S = window.__mp4agif || (window.__mp4agif = {sent: new Map(), probes: new Map(), blobs: new Map(), styled: new WeakSet(), pass: 0, still: 0});
  const found = [];
  const abs = u => { if (!u) return null; try { const x = new URL(u, document.baseURI); x.hash = ''; return /^(https?|data|blob):$/.test(x.protocol) ? x.href : null } catch (e) { return null } };
  // las imágenes incrustadas muy pequeñas son huecos mientras carga la de verdad
  const real = u => u && (!u.startsWith('data:') || /^data:image\//.test(u) && u.length > 2000 && u.length < 2e7);
  const add = (urls, other, thumb, w, h) => {
    const ok = [...new Set(urls.map(abs).filter(real))];
    const web = ok.filter(u => u.startsWith('http')), list = web.length ? web : ok.slice(0, 1);
    if (!list.length) return;
    if (list[0].startsWith('blob:')) return blob(list[0], w, h);
    const more = [...new Set(other.map(abs))].filter(u => u && u.startsWith('http') && !list.includes(u));
    // la misma foto puede salir en varios sitios: solo se repite si ahora se sabe más de ella
    const before = S.sent.get(list[0]), known = list.length + more.length;
    if (before && before.w >= w && before.known >= known) return;
    S.sent.set(list[0], {w: Math.max(w, before ? before.w : 0), known: Math.max(known, before ? before.known : 0)});
    thumb = thumb && abs(thumb);
    found.push({urls: list, other: more, thumb: thumb && thumb.startsWith('http') ? thumb : null, w, h});
  };
  // solo la propia página puede leer sus blob:, así que se los lleva enteros
  const blob = (u, w, h) => {
    const b = S.blobs.get(u);
    if (b) { if (b.data) { add([b.data], [], null, w, h); b.data = null } return }
    const entry = {data: null}; S.blobs.set(u, entry);
    fetch(u).then(r => r.blob()).then(d => {
      if (!/^image\//.test(d.type) || d.size > 1.5e7) return;
      const f = new FileReader(); f.onload = () => { entry.data = f.result }; f.readAsDataURL(d);
    }).catch(() => {});
  };
  // las imágenes de fondo no dicen su tamaño: se averigua con la copia que ya tiene el navegador
  const probe = u => {
    let i = S.probes.get(u);
    if (!i) { i = new Image(); i.src = u; S.probes.set(u, i) }
    if (i.complete && i.naturalWidth) add([u], [], u, i.naturalWidth, i.naturalHeight);
  };
  const srcset = (text, shown) => [...(text || '').matchAll(/(\S*[^,\s])(?:\s+([\d.]+)([wx]))?\s*(?:,|$)/g)]
    .map(m => ({url: m[1], w: !m[2] ? 0 : m[3] === 'w' ? +m[2] : m[2] * shown, x: m[3] === 'x' ? +m[2] : 0}));

  const image = i => {
    const shown = i.clientWidth || 300;
    const sets = [...srcset(i.getAttribute('srcset'), shown), ...srcset(i.dataset.srcset || i.dataset.lazySrcset, shown)];
    if (i.parentElement && i.parentElement.tagName === 'PICTURE')
      for (const s of i.parentElement.querySelectorAll('source')) sets.push(...srcset(s.getAttribute('srcset') || s.dataset.srcset, shown));
    const sized = sets.filter(s => s.w).sort((a, b) => b.w - a.w);
    const a = i.closest('a[href]'), linked = a && /\.(jpe?g|png|webp|gif|avif|bmp)$/i.test(a.pathname) ? [a.href] : [];
    const d = i.dataset, lazy = [d.original, d.full, d.fullSrc, d.zoomImage, d.large, d.lazySrc, d.src].filter(Boolean);
    // más pequeña que esto suele ser un hueco, no la foto
    const loaded = i.naturalWidth > 32 && i.currentSrc;
    const urls = [...linked, ...lazy.slice(0, 4), ...sized.slice(0, 2).map(s => s.url), i.currentSrc, i.src];
    // si aún no se ha cargado y no hay otra dirección, se espera
    if (!i.complete && !sized.length && !lazy.length && !linked.length) return;
    // con srcset, naturalWidth no son los píxeles del archivo, sino los que ocupa
    const n = i.naturalWidth, top = sized[0], w = Math.round(!loaded || !top ? n : top.x ? n * top.x : top.w);
    // si lo que se ve es una miniatura de otra más grande, el tamaño se mide después (0 = no se sabe)
    const known = !lazy.length && !linked.length || abs(urls[0]) === loaded;
    add(urls, sets.map(s => s.url), loaded || null, known ? w : 0, known && n ? Math.round(i.naturalHeight * w / n) : 0);
  };

  // leer los estilos de una página grande la haría ir a tirones: los de lo que ya se ha visto, solo de vez en cuando
  const all = S.pass++ % 6 === 0;
  let scroller = null, area = 0;
  const visit = root => {
    for (const e of root.querySelectorAll('*')) {
      if (e.shadowRoot) visit(e.shadowRoot);
      if (e.tagName === 'IMG') { image(e); continue }
      if (e.tagName === 'image' && e.href) { const u = abs(e.href.baseVal); if (real(u)) probe(u) }
      if (!all && S.styled.has(e)) continue;
      S.styled.add(e);
      const style = getComputedStyle(e);
      if (style.backgroundImage !== 'none')
        for (const m of style.backgroundImage.matchAll(/url\("(.*?)"\)/g)) { const u = abs(m[1]); if (real(u) && !u.startsWith('blob:')) probe(u) }
      if (scroll && /auto|scroll/.test(style.overflowY) && e.scrollHeight > e.clientHeight + 50) {
        const s = e.clientWidth * e.clientHeight; if (s > area) { area = s; scroller = e }
      }
    }
  };
  visit(document);
  for (const m of document.querySelectorAll('meta[property="og:image"],meta[name="twitter:image"]')) { const u = abs(m.content); if (real(u)) probe(u) }

  if (scroll) {
    const page = document.scrollingElement || document.documentElement;
    if (scroller && (all || !S.scroller)) S.scroller = {e: scroller, area};
    if (S.scroller && S.scroller.e.isConnected) ({e: scroller, area} = S.scroller); else scroller = null;
    // algunas webs no mueven la página, sino un recuadro interior
    if (page.scrollHeight > page.clientHeight + 50 || !scroller || area < innerWidth * innerHeight / 3) scroller = page;
    const before = scroller.scrollTop, height = scroller.scrollHeight;
    scroller.scrollBy({top: scroller.clientHeight * .8, behavior: 'instant'});
    S.still = scroller.scrollTop > before + 1 || height !== S.height || found.length ? 0 : S.still + 1;
    S.height = height;
  }
  return {photos: found, page: location.href, still: S.still, ready: document.readyState === 'complete'};
})
