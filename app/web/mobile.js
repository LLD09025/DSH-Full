(function () {
  try {
    if (window.__dshMobilePolish) return;
    window.__dshMobilePolish = true;

    var head = document.head || document.documentElement;
    var viewport = document.querySelector('meta[name="viewport"]');
    if (viewport) {
      viewport.setAttribute('content',
        'width=device-width, initial-scale=1, viewport-fit=cover, maximum-scale=5');
    }
    var theme = document.createElement('meta');
    theme.name = 'theme-color';
    theme.content = '#151517';
    head.appendChild(theme);

    if (window.__dshMobileCss) {
      var style = document.createElement('style');
      style.textContent = window.__dshMobileCss;
      head.appendChild(style);
      window.__dshMobileCss = null;
    }

    // 悬浮「新对话」：按上游自己的文案点它的按钮，找不到就静默不做事
    function findByText(words) {
      var nodes = document.querySelectorAll('button, [role="button"], a');
      for (var i = 0; i < nodes.length; i++) {
        var text = (nodes[i].textContent || '').trim();
        var label = (nodes[i].getAttribute('aria-label') || '').trim();
        for (var w = 0; w < words.length; w++) {
          if (text === words[w] || label === words[w]) return nodes[i];
        }
      }
      return null;
    }

    function addFab() {
      if (document.getElementById('__dsh_fab')) return;
      var fab = document.createElement('button');
      fab.id = '__dsh_fab';
      fab.textContent = '＋';
      fab.title = '新对话';
      fab.style.cssText = [
        'position:fixed', 'right:14px', 'bottom:calc(96px + env(safe-area-inset-bottom, 0px))',
        'width:48px', 'height:48px', 'border-radius:24px', 'border:none',
        'background:linear-gradient(135deg,#a99bff,#7c9dff)', 'color:#fff',
        'font-size:24px', 'line-height:1', 'box-shadow:0 6px 18px rgba(0,0,0,.35)',
        'z-index:2147483000', 'display:flex', 'align-items:center', 'justify-content:center'
      ].join(';');
      fab.addEventListener('click', function () {
        var target = findByText(['新对话', '新建对话', 'New chat', 'New Chat', 'New conversation']);
        if (target) {
          target.click();
        } else {
          fab.textContent = '…';
          setTimeout(function () { fab.textContent = '＋'; }, 800);
        }
      });
      document.body.appendChild(fab);
    }

    // 渲染看门狗：10 秒后正文仍为空 → 重载一次（最多一次）
    try {
      setTimeout(function () {
        var text = (document.body && document.body.innerText || '').trim();
        if (text.length < 20 && !sessionStorage.getItem('__dshWatch')) {
          sessionStorage.setItem('__dshWatch', '1');
          location.reload();
        }
      }, 10000);
    } catch (e) {}

    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', addFab);
    } else {
      addFab();
    }
  } catch (e) {}
})();
