// Plays each screenshot as if someone were using the app: highlights sweep across, notes appear.
// The page holds the real screenshot. This lays small "before" patches over it and wipes them away,
// so without this script, or with reduced motion, the finished screenshot is simply there.
(() => {
  // Per screenshot: [kind, left, top, width, height] in % of the picture. h highlight, n note line, w chart.
  const STEPS = {
    'indexium-android-tablet-notebook': [["h", 3.875, 17.912, 38.75, 4.835], ["h", 3.875, 22.747, 14.75, 4.725], ["h", 18.625, 22.747, 22.875, 4.725], ["n", 60.375, 31.209, 22.625, 3.077], ["n", 60.375, 34.286, 22.625, 3.187], ["n", 60.375, 37.473, 22.625, 3.077], ["n", 60.375, 40.549, 22.625, 3.187]],
    'indexium-android-notebook-phone': [["h", 6.719, 28.27, 70.938, 2.672], ["n", 9.688, 67.37, 51.562, 1.899], ["n", 9.688, 69.269, 51.562, 1.828], ["n", 9.688, 71.097, 51.562, 1.828], ["n", 9.688, 72.925, 51.562, 1.828]],
    'indexium-android-highlights': [["h", 6.719, 28.27, 70.938, 2.672], ["h", 22.969, 61.674, 36.719, 2.321], ["h", 6.719, 70.042, 52.812, 2.672]],
    'indexium-android-reading-maths': [["w", 19.219, 48.242, 66.406, 17.792]],
    'indexium-linux-pdf-notebook': [["h", 12.712, 27.5, 35.678, 4.625], ["h", 20.847, 82.625, 32.712, 3.875], ["n", 66.102, 21.375, 12.881, 1.875], ["n", 66.102, 23.25, 12.881, 2.0], ["n", 66.102, 25.25, 12.881, 2.0]]
  };
  const still = matchMedia('(prefers-reduced-motion: reduce)');
  if (still.matches || !Element.prototype.animate || !window.IntersectionObserver) return;
  document.documentElement.classList.add('motion');

  const seen = new Map();
  const io = new IntersectionObserver(list => {
    for (const e of list) if (e.isIntersecting) { io.unobserve(e.target); seen.get(e.target)(); }
  }, { threshold: 0.35 });
  const whenSeen = (el, run) => { seen.set(el, run); io.observe(el); };

  const groups = new Map();
  for (const img of document.querySelectorAll('.shot img, .shots img')) {
    const name = img.getAttribute('src').replace(/^img\/|\.webp$/g, '');
    const steps = STEPS[name];
    if (!steps) continue;
    const box = document.createElement('div');
    box.className = 'play';
    img.replaceWith(box);
    box.append(img);
    const covers = steps.map(([kind, x, y, w, h]) => {
      const c = document.createElement('i');
      c.className = 'cover';
      c.style.cssText = `left:${x}%;top:${y}%;width:${w}%;height:${h}%;` +
        `background-image:url(img/${name}-before.webp);background-size:${1e4 / w}% ${1e4 / h}%;` +
        `background-position:${x / (100 - w) * 100}% ${y / (100 - h) * 100}%`;
      box.append(c);
      return c;
    });
    const dot = document.createElement('i');
    dot.className = 'finger';
    box.append(dot);

    let running = [];
    const play = () => {
      running.forEach(a => a.cancel());
      running = [];
      let t = 500;
      steps.forEach(([kind, x, y, w, h], i) => {
        const long = kind === 'h' ? 260 + w * 12 : kind === 'n' ? 420 : 1500;
        const at = { duration: long, delay: t, easing: kind === 'n' ? 'linear' : 'ease-in-out', fill: 'both' };
        running.push(covers[i].animate([{ clipPath: 'inset(0 0 0 0)' }, { clipPath: 'inset(0 0 0 100%)' }], at));
        if (kind === 'h') {
          const top = y + h / 2 + '%';
          running.push(dot.animate([
            { left: x + '%', top, opacity: 0 },
            { left: x + '%', top, opacity: 1, offset: 0.08 },
            { left: x + w + '%', top, opacity: 1, offset: 0.92 },
            { left: x + w + '%', top, opacity: 0 },
          ], { ...at, fill: 'none' }));
        }
        t += long + (kind === 'h' ? 160 : 60);
      });
    };
    // One button for a single picture, and one for a whole row of them.
    const group = img.closest('.shots') || img.closest('.shot');
    if (!groups.has(group)) {
      const again = document.createElement('button');
      again.type = 'button';
      again.className = 'again';
      again.textContent = 'Play again';
      again.addEventListener('click', () => groups.get(group).forEach(p => p()));
      groups.set(group, []);
      group.matches('.shots') ? group.after(again) : box.after(again);
    }
    groups.get(group).push(play);
    // Start when the picture and its patches are there, so nothing jumps.
    const before = new Image();
    before.src = `img/${name}-before.webp`;
    whenSeen(box, () => Promise.all([img.decode(), before.decode()]).then(play, () => box.classList.add('done')));
    still.addEventListener('change', () => { running.forEach(a => a.finish()); });
  }

  // Cards and pictures rise into place, a little after one another. Only those below the first screen.
  for (const row of document.querySelectorAll('.grid, .steps, .shots')) {
    if (row.getBoundingClientRect().top < innerHeight) continue;
    [...row.children].forEach((el, i) => {
      el.classList.add('rise');
      el.style.transitionDelay = i % 4 * 80 + 'ms';
    });
    const rise = new IntersectionObserver(l => {
      if (l.some(e => e.isIntersecting)) { [...row.children].forEach(el => el.classList.add('up')); rise.disconnect(); }
    }, { rootMargin: '0px 0px -8% 0px' });
    rise.observe(row);
  }
})();
