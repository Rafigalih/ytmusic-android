          // Sampul mini player bisa berupa elemen terpisah: harus ikut digeser
          var movedThumbs = [];
          function moveThumb(el, ty) {
            el.__ytlThY = ty;
            var prop = canTranslate ? 'translate' : 'transform';
            if (!ty) { el.style.removeProperty(prop); return; }
            el.style.setProperty(prop, canTranslate ? '0 ' + (-ty) + 'px' : 'translateY(' + (-ty) + 'px)', 'important');
          }
          function syncThumbs(bars, want) {
            var found = [];
            var cands = want ? document.querySelectorAll('ytmusic-player, video, #song-image, ytmusic-player-page img') : [];
            for (var b = 0; b < bars.length; b++) {
              var pb = bars[b], ty = pb.__ytlTy || 0;
              var br = pb.getBoundingClientRect();
              if (!ty || br.width < 20 || br.height < 20) continue;
              for (var i = 0; i < cands.length; i++) {
                if (pb.contains(cands[i])) continue;
                // cari pembungkus terluar yang masih seukuran sampul
                var n = cands[i], el = null;
                while (n && n !== document.body && n !== document.documentElement) {
                  var s = n.getBoundingClientRect();
                  if (s.width > 150 || s.height > 150) break;
                  if (s.width >= 24 && s.height >= 24) el = n;
                  n = n.parentElement;
                }
                if (!el || found.indexOf(el) >= 0) continue;
                var r = el.getBoundingClientRect();
                var asal = r.top + r.height / 2 + (el.__ytlThY || 0);   // posisi sebelum digeser
                if (asal < br.top + ty - 20 || asal > br.bottom + ty + 20 || r.left > br.left + br.width / 2) continue;
                found.push(el);
                if (el.__ytlThY !== ty) moveThumb(el, ty);
              }
            }
            // kembalikan yang tidak lagi jadi sampul mini (mis. saat layar pemutar dibuka)
            for (var k = 0; k < movedThumbs.length; k++) {
              if (found.indexOf(movedThumbs[k]) < 0) moveThumb(movedThumbs[k], 0);
            }
            movedThumbs = found;
          }
          function liftPlayerBar() {
            var bars = allPlayerBars();
            if (!bars.length) return;
            var v = barPx();
            var want = (v > 0 && location.pathname !== '/watch') ? v + MINI_GAP : 0;
            var any = false;
            for (var i = 0; i < bars.length; i++) { if (liftOne(bars[i], want)) any = true; }
            syncThumbs(bars, want);
            var root = document.documentElement;
            if (any) root.classList.add('ytl-card'); else root.classList.remove('ytl-card');
          }
          setInterval(function () { if (active()) liftPlayerBar(); }, 150);
