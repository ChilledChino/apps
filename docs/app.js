(function () {
  const MC_FAMILIES = ['All', '26.x', '1.21.x', '1.20.x', '1.8 - 1.19', 'Proxy', 'Standalone'];
  const KIND_LABELS = {
    all: 'All',
    plugins: 'Plugins',
    mods: 'Mods',
    proxies: 'Proxies',
    sidecar: 'Sidecar',
  };

  const els = {
    navWrap: document.getElementById('nav-wrap'),
    backdrop: document.getElementById('backdrop'),
    menuOpen: document.getElementById('menu-open'),
    menuClose: document.getElementById('menu-close'),
    sideNav: document.getElementById('side-nav'),
    breadcrumbs: document.getElementById('breadcrumbs'),
    stage: document.getElementById('stage'),
    repoLink: document.getElementById('repo-link'),
    releasesTopLink: document.getElementById('releases-top-link'),
    dockRepo: document.getElementById('dock-repo'),
    updatedAt: document.getElementById('updated-at'),
    contentScroll: document.getElementById('content-scroll'),
  };

  let catalog = { repository: 'chilledchino/apps', updatedAt: null, sections: [], apps: [] };
  let route = { view: 'home', section: null, game: null, app: null };
  let filters = {
    query: '',
    mc: 'All',
    kind: 'all',
    loaders: new Set(),
    version: 'all',
  };

  function clear(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = text;
    return node;
  }

  function setDrawerOpen(open) {
    els.navWrap.classList.toggle('open', open);
    els.backdrop.hidden = !open;
  }

  function formatBytes(bytes) {
    if (typeof bytes !== 'number' || Number.isNaN(bytes)) return '';
    if (bytes < 1024) return bytes + ' B';
    const kb = bytes / 1024;
    if (kb < 1024) return kb.toFixed(1) + ' KB';
    return (kb / 1024).toFixed(2) + ' MB';
  }

  function formatDate(iso) {
    if (!iso) return 'Not published yet';
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' });
  }

  function readRoute() {
    const params = new URLSearchParams(window.location.hash.replace(/^#/, ''));
    const app = params.get('app');
    const game = params.get('game');
    const section = params.get('section');
    if (app) return { view: 'app', section: null, game: null, app };
    if (section && game) return { view: 'game', section, game, app: null };
    if (section) return { view: 'section', section, game: null, app: null };
    return { view: 'home', section: null, game: null, app: null };
  }

  function navigate(nextRoute, resetFilters = false) {
    route = nextRoute;
    setDrawerOpen(false);
    if (resetFilters) {
      filters = { query: '', mc: 'All', kind: 'all', loaders: new Set(), version: 'all' };
    }
    const params = new URLSearchParams();
    if (route.view === 'app' && route.app) params.set('app', route.app);
    else if (route.view === 'game') {
      params.set('section', route.section);
      params.set('game', route.game);
    } else if (route.view === 'section') {
      params.set('section', route.section);
    }
    const hash = params.toString() ? '#' + params.toString() : '#';
    if (window.location.hash !== hash) history.pushState(null, '', hash);
    render();
    if (els.contentScroll) els.contentScroll.scrollTop = 0;
  }

  function renderSidebar() {
    clear(els.sideNav);

    els.sideNav.appendChild(el('div', 'ch-cap', 'Explore'));
    const topList = el('div', 'side-list');

    const homeBtn = el('button', 'ch-link' + (route.view === 'home' ? ' active' : ''));
    homeBtn.type = 'button';
    homeBtn.appendChild(el('span', '', 'Home'));
    homeBtn.addEventListener('click', () => navigate({ view: 'home' }));
    topList.appendChild(homeBtn);

    for (const sec of catalog.sections || []) {
      const count = (catalog.apps || []).filter((a) => a.category === sec.id).length;
      if (sec.href) {
        const link = el('a', 'ch-link');
        link.href = sec.href;
        if (sec.icon) {
          const ic = document.createElement('img');
          ic.className = 'ch-link-icon';
          ic.src = sec.icon;
          ic.alt = '';
          link.appendChild(ic);
        }
        link.appendChild(el('span', '', sec.name));
        link.appendChild(el('span', 'ch-link-meta', '↗'));
        topList.appendChild(link);
        continue;
      }

      if (!sec.available || !count) continue;
      const isSectionActive =
        (route.view === 'section' && route.section === sec.id) ||
        (route.view === 'game' && route.section === sec.id) ||
        (route.view === 'app' &&
          (catalog.apps || []).some((a) => a.id === route.app && a.category === sec.id));

      const secBtn = el('button', 'ch-link' + (route.view === 'section' && route.section === sec.id ? ' active' : ''));
      secBtn.type = 'button';
      if (sec.icon) {
        const ic = document.createElement('img');
        ic.className = 'ch-link-icon';
        ic.src = sec.icon;
        ic.alt = '';
        secBtn.appendChild(ic);
      }
      secBtn.appendChild(el('span', '', sec.name));
      secBtn.appendChild(el('span', 'ch-link-meta', String(count)));
      secBtn.addEventListener('click', () => navigate({ view: 'section', section: sec.id }));
      topList.appendChild(secBtn);

      const appsInSec = (catalog.apps || []).filter((a) => a.category === sec.id);
      if (isSectionActive || appsInSec.length) {
        const sub = el('div', 'v2-items');
        for (const app of appsInSec) {
          const appBtn = el('button', 'ch-link' + (route.view === 'app' && route.app === app.id ? ' active' : ''));
          appBtn.type = 'button';
          if (app.gameIcon) {
            const gic = document.createElement('img');
            gic.className = 'ch-link-icon';
            gic.src = app.gameIcon;
            gic.alt = '';
            appBtn.appendChild(gic);
          }
          appBtn.appendChild(el('span', '', (app.gameName || app.name) + (app.editionName ? ' · Java' : '')));
          if (app.latest) appBtn.appendChild(el('span', 'ch-link-meta', 'v' + app.latest));
          appBtn.addEventListener('click', () => navigate({ view: 'app', app: app.id }, true));
          sub.appendChild(appBtn);
        }
        topList.appendChild(sub);
      }
    }

    els.sideNav.appendChild(topList);
  }

  function renderBreadcrumbs() {
    clear(els.breadcrumbs);
    const items = [{ label: 'Apps', action: () => navigate({ view: 'home' }) }];

    if (route.view === 'section' || route.view === 'game' || route.view === 'app') {
      const appObj = route.app ? (catalog.apps || []).find((a) => a.id === route.app) : null;
      const sectionId = appObj ? appObj.category : route.section;
      const sectionObj = (catalog.sections || []).find((s) => s.id === sectionId);
      const sectionLabel = sectionObj ? sectionObj.name : sectionId;

      if (route.view === 'section') {
        items.push({ label: sectionLabel });
      } else {
        items.push({
          label: sectionLabel,
          action: () => navigate({ view: 'section', section: sectionId }),
        });

        const gameId = appObj ? appObj.game : route.game;
        const gameApps = (catalog.apps || []).filter((a) => a.category === sectionId && a.game === gameId);
        const gameLabel = (gameApps[0] && gameApps[0].gameName) || gameId;

        if (route.view === 'game') {
          items.push({ label: gameLabel });
        } else if (appObj) {
          items.push({
            label: gameLabel,
            action: () => navigate({ view: 'game', section: sectionId, game: gameId }),
          });
          items.push({ label: appObj.editionName || appObj.name });
        }
      }
    }

    items.forEach((item, idx) => {
      if (idx > 0) els.breadcrumbs.appendChild(el('span', 'crumb-sep', '/'));
      if (item.action && idx < items.length - 1) {
        const btn = el('button', 'crumb-btn', item.label);
        btn.type = 'button';
        btn.addEventListener('click', item.action);
        els.breadcrumbs.appendChild(btn);
      } else {
        els.breadcrumbs.appendChild(el('span', 'crumb-current', item.label));
      }
    });
  }

  function makeTile({ icon, title, desc, badgeText, badgeClass, available, href, onClick }) {
    const node = href ? el('a', 'tile') : el('button', 'tile');
    if (href) {
      node.href = href;
    } else {
      node.type = 'button';
      if (!available) node.disabled = true;
    }

    const img = document.createElement('img');
    img.className = 'tile-icon';
    img.src = icon;
    img.alt = '';
    node.appendChild(img);

    const head = el('div', 'tile-head');
    head.appendChild(el('h3', 'tile-title', title));
    if (badgeText) head.appendChild(el('span', 'badge ' + (badgeClass || ''), badgeText));
    node.appendChild(head);

    if (desc) node.appendChild(el('p', 'tile-desc', desc));
    if (!href && available && onClick) node.addEventListener('click', onClick);
    return node;
  }

  function renderHome() {
    const head = el('div', 'view-head');
    head.appendChild(el('p', 'view-eyebrow', 'Aserith'));
    head.appendChild(el('h2', 'view-title', 'Choose a product area'));
    head.appendChild(
      el('p', 'view-sub', 'Browse Aserith packages, server plugins, and companion destinations.')
    );
    els.stage.appendChild(head);

    const grid = el('div', 'tile-grid');
    for (const sec of catalog.sections || []) {
      const count = (catalog.apps || []).filter((a) => a.category === sec.id).length;
      const isExternal = Boolean(sec.href);
      const available = isExternal || (Boolean(sec.available) && count > 0);
      const badgeText = isExternal ? 'Open' : available ? count + (count === 1 ? ' app' : ' apps') : 'Soon';

      grid.appendChild(
        makeTile({
          icon: sec.icon,
          title: sec.name,
          desc: sec.description,
          badgeText,
          badgeClass: isExternal ? '' : available ? 'accent' : '',
          available,
          href: sec.href || null,
          onClick: isExternal ? null : () => navigate({ view: 'section', section: sec.id }),
        })
      );
    }
    els.stage.appendChild(grid);
  }

  function renderSection(sectionId) {
    const sec = (catalog.sections || []).find((s) => s.id === sectionId);
    const apps = (catalog.apps || []).filter((a) => a.category === sectionId);

    const head = el('div', 'view-head');
    head.appendChild(el('p', 'view-eyebrow', 'Category'));
    head.appendChild(el('h2', 'view-title', sec ? sec.name : sectionId));
    head.appendChild(
      el('p', 'view-sub', (sec && sec.description) || 'Select a platform or game to inspect editions and builds.')
    );
    els.stage.appendChild(head);

    const games = new Map();
    for (const app of apps) {
      const key = app.game || app.slug;
      if (!games.has(key)) games.set(key, []);
      games.get(key).push(app);
    }

    const grid = el('div', 'tile-grid');
    for (const [gameKey, gameApps] of games.entries()) {
      const first = gameApps[0];
      grid.appendChild(
        makeTile({
          icon: first.gameIcon || 'icons/games/minecraft.png',
          title: first.gameName || first.name,
          desc: first.gameDescription || first.summary,
          badgeText: gameApps.length + (gameApps.length === 1 ? ' edition' : ' editions'),
          badgeClass: 'accent',
          available: true,
          onClick: () => navigate({ view: 'game', section: sectionId, game: gameKey }),
        })
      );
    }
    els.stage.appendChild(grid);
  }

  function renderGame(sectionId, gameId) {
    const gameApps = (catalog.apps || []).filter(
      (a) => a.category === sectionId && (a.game || a.slug) === gameId
    );
    const first = gameApps[0];

    const head = el('div', 'view-head');
    head.appendChild(el('p', 'view-eyebrow', (first && first.gameName) || gameId));
    head.appendChild(el('h2', 'view-title', 'Select an edition'));
    head.appendChild(
      el('p', 'view-sub', 'Pick an edition to filter supported server software, loaders, and versions.')
    );
    els.stage.appendChild(head);

    const grid = el('div', 'tile-grid');
    for (const app of gameApps) {
      grid.appendChild(
        makeTile({
          icon: app.editionIcon || app.gameIcon,
          title: app.editionName || app.name,
          desc: app.editionDescription || app.summary,
          badgeText: app.latest ? 'v' + app.latest : (app.platforms ? app.platforms.length + ' loaders' : 'Soon'),
          badgeClass: app.latest ? 'ok mono' : 'accent',
          available: true,
          onClick: () => navigate({ view: 'app', app: app.id }, true),
        })
      );
    }
    els.stage.appendChild(grid);
  }

  function matchesArtifact(item, versionStr) {
    if (filters.kind !== 'all' && item.kind !== filters.kind) return false;
    if (filters.mc !== 'All') {
      const fams = item.mcFamilies || [];
      if (!fams.includes(filters.mc)) return false;
    }
    if (filters.loaders.size > 0 && !filters.loaders.has(item.loaderKey || item.loader)) {
      return false;
    }
    if (filters.query) {
      const hay = [
        item.name,
        item.loader,
        item.target,
        item.mcLabel,
        item.java,
        item.kind,
        versionStr || '',
      ]
        .join(' ')
        .toLowerCase();
      if (!hay.includes(filters.query)) return false;
    }
    return true;
  }

  function renderArtifactRow(item, isPreview) {
    const row = el('div', 'artifact-row');

    const loaderCell = el('div', 'loader-cell');
    if (item.icon) {
      const icon = document.createElement('img');
      icon.className = 'loader-icon';
      icon.src = item.icon;
      icon.alt = '';
      icon.loading = 'lazy';
      icon.decoding = 'async';
      loaderCell.appendChild(icon);
    }
    const loaderInfo = el('div');
    loaderInfo.appendChild(el('div', 'loader-name', item.loader || item.name));
    if (item.target) loaderInfo.appendChild(el('div', 'loader-target', item.target));
    loaderCell.appendChild(loaderInfo);
    row.appendChild(loaderCell);

    const compat = el('div', 'compat-cell');
    if (item.kind) compat.appendChild(el('span', 'tag', KIND_LABELS[item.kind] || item.kind));
    if (item.mcLabel) compat.appendChild(el('span', 'tag mono', item.mcLabel));
    if (item.java) compat.appendChild(el('span', 'tag', item.java));
    row.appendChild(compat);

    const fileCell = el('div', 'file-cell');
    if (isPreview) {
      fileCell.appendChild(
        document.createTextNode('aserith-minecraft-metrics-' + (item.loaderKey || 'loader') + '-<ver>.jar')
      );
      fileCell.appendChild(el('span', 'file-size', 'Awaiting first release'));
    } else {
      fileCell.appendChild(document.createTextNode(item.name));
      const sz = formatBytes(item.size);
      if (sz) fileCell.appendChild(el('span', 'file-size', sz));
    }
    row.appendChild(fileCell);

    if (isPreview) {
      row.appendChild(el('span', 'badge', 'Pending'));
    } else {
      const dl = el('a', 'ch-btn primary sm', 'Download');
      dl.href = item.url;
      dl.target = '_blank';
      dl.rel = 'noopener noreferrer';
      row.appendChild(dl);
    }

    return row;
  }

  function renderApp(appId) {
    const app = (catalog.apps || []).find((a) => a.id === appId);
    if (!app) {
      els.stage.appendChild(el('div', 'empty-state', 'App not found in catalog.'));
      return;
    }

    const head = el('div', 'project-head');
    const idWrap = el('div', 'project-id');
    const icon = document.createElement('img');
    icon.className = 'project-icon';
    icon.src = app.gameIcon || app.editionIcon || 'icons/games/minecraft.png';
    icon.alt = '';
    idWrap.appendChild(icon);

    const meta = el('div');
    const titleRow = el('div', 'project-title-row');
    titleRow.appendChild(el('h2', 'project-title', app.name));
    if (app.editionName) titleRow.appendChild(el('span', 'badge accent', app.editionName));
    titleRow.appendChild(
      el('span', app.latest ? 'badge ok mono' : 'badge', app.latest ? 'Latest v' + app.latest : 'Pending first release')
    );
    meta.appendChild(titleRow);
    if (app.summary) meta.appendChild(el('p', 'project-summary', app.summary));
    idWrap.appendChild(meta);
    head.appendChild(idWrap);

    const ghRel = el('a', 'ch-btn sm', 'GitHub Releases');
    ghRel.href = 'https://github.com/' + catalog.repository + '/releases';
    ghRel.target = '_blank';
    ghRel.rel = 'noopener noreferrer';
    head.appendChild(ghRel);
    els.stage.appendChild(head);

    const grid = el('div', 'modrinth-grid');

    const sidebar = el('aside', 'filters');

    const searchBlock = el('div', 'filter-block');
    searchBlock.appendChild(el('label', 'filter-label', 'Search'));
    const searchInput = el('input', 'search-input');
    searchInput.type = 'search';
    searchInput.placeholder = 'Filter loader, version, jar...';
    searchInput.value = filters.query;
    let releaseLimit = 3;
    let searchTimer = null;
    searchInput.addEventListener('input', (e) => {
      filters.query = e.target.value.trim().toLowerCase();
      if (searchTimer) clearTimeout(searchTimer);
      searchTimer = setTimeout(renderResultsOnly, 120);
    });
    searchBlock.appendChild(searchInput);
    sidebar.appendChild(searchBlock);

    const mcBlock = el('div', 'filter-block');
    mcBlock.appendChild(el('span', 'filter-label', 'Minecraft Version'));
    const mcWrap = el('div', 'chip-wrap');
    for (const fam of MC_FAMILIES) {
      const chip = el('button', 'chip mono', fam);
      chip.type = 'button';
      chip.setAttribute('aria-pressed', filters.mc === fam ? 'true' : 'false');
      chip.addEventListener('click', () => {
        filters.mc = fam;
        renderAppView();
      });
      mcWrap.appendChild(chip);
    }
    mcBlock.appendChild(mcWrap);
    sidebar.appendChild(mcBlock);

    const kindBlock = el('div', 'filter-block');
    kindBlock.appendChild(el('span', 'filter-label', 'Artifact Type'));
    const kindWrap = el('div', 'chip-wrap');
    for (const [key, label] of Object.entries(KIND_LABELS)) {
      const chip = el('button', 'chip', label);
      chip.type = 'button';
      chip.setAttribute('aria-pressed', filters.kind === key ? 'true' : 'false');
      chip.addEventListener('click', () => {
        filters.kind = key;
        renderAppView();
      });
      kindWrap.appendChild(chip);
    }
    kindBlock.appendChild(kindWrap);
    sidebar.appendChild(kindBlock);

    const platforms = app.platforms || [];
    if (platforms.length) {
      const loaderBlock = el('div', 'filter-block');
      loaderBlock.appendChild(el('span', 'filter-label', 'Server / Loader'));
      const loaderList = el('div', 'loader-filter-list');
      for (const p of platforms) {
        const key = p.loaderKey || p.loader;
        const btn = el('button', 'loader-opt');
        btn.type = 'button';
        btn.setAttribute('aria-pressed', filters.loaders.has(key) ? 'true' : 'false');
        if (p.icon) {
          const ic = document.createElement('img');
          ic.src = p.icon;
          ic.alt = '';
          btn.appendChild(ic);
        }
        btn.appendChild(el('span', '', p.loader));
        btn.addEventListener('click', () => {
          if (filters.loaders.has(key)) filters.loaders.delete(key);
          else filters.loaders.add(key);
          renderAppView();
        });
        loaderList.appendChild(btn);
      }
      loaderBlock.appendChild(loaderList);
      sidebar.appendChild(loaderBlock);
    }

    const releases = app.releases || [];
    if (releases.length > 1) {
      const verBlock = el('div', 'filter-block');
      verBlock.appendChild(el('span', 'filter-label', 'Release Version'));
      const verWrap = el('div', 'chip-wrap');
      const allChip = el('button', 'chip', 'All');
      allChip.type = 'button';
      allChip.setAttribute('aria-pressed', filters.version === 'all' ? 'true' : 'false');
      allChip.addEventListener('click', () => {
        filters.version = 'all';
        renderAppView();
      });
      verWrap.appendChild(allChip);

      for (const rel of releases) {
        const chip = el('button', 'chip mono', 'v' + rel.version);
        chip.type = 'button';
        chip.setAttribute('aria-pressed', filters.version === rel.version ? 'true' : 'false');
        chip.addEventListener('click', () => {
          filters.version = rel.version;
          renderAppView();
        });
        verWrap.appendChild(chip);
      }
      verBlock.appendChild(verWrap);
      sidebar.appendChild(verBlock);
    }

    const hasActiveFilter =
      filters.query ||
      filters.mc !== 'All' ||
      filters.kind !== 'all' ||
      filters.loaders.size > 0 ||
      filters.version !== 'all';

    if (hasActiveFilter) {
      const resetBtn = el('button', 'ch-btn sm', 'Reset filters');
      resetBtn.type = 'button';
      resetBtn.addEventListener('click', () => {
        filters = { query: '', mc: 'All', kind: 'all', loaders: new Set(), version: 'all' };
        renderAppView();
      });
      sidebar.appendChild(resetBtn);
    }

    grid.appendChild(sidebar);

    const resultsPane = el('div', 'results-pane');
    grid.appendChild(resultsPane);
    els.stage.appendChild(grid);

    function renderResultsOnly() {
      clear(resultsPane);

      if (!releases.length) {
        const matched = platforms.filter((p) => matchesArtifact(p, ''));
        const bar = el('div', 'results-bar');
        bar.appendChild(el('span', '', 'Showing ' + matched.length + ' of ' + platforms.length + ' supported platforms'));
        resultsPane.appendChild(bar);

        resultsPane.appendChild(
          el(
            'div',
            'notice',
            'No releases are published yet. Once the release workflow runs on master, versioned downloads will appear here.'
          )
        );

        if (!matched.length) {
          resultsPane.appendChild(el('div', 'empty-state', 'No loaders match the active filters.'));
          return;
        }

        const card = el('section', 'release-card');
        const rHead = el('div', 'release-head');
        const tGroup = el('div', 'release-title-group');
        tGroup.appendChild(el('h3', 'release-ver', 'Supported platforms'));
        tGroup.appendChild(el('span', 'badge', 'Preview'));
        rHead.appendChild(tGroup);
        card.appendChild(rHead);

        const rows = el('div', 'artifact-rows');
        for (const p of matched) rows.appendChild(renderArtifactRow(p, true));
        card.appendChild(rows);
        resultsPane.appendChild(card);
        return;
      }

      const targetReleases =
        filters.version === 'all' ? releases : releases.filter((r) => r.version === filters.version);

      let totalVisible = 0;
      let totalArtifacts = 0;
      const matchedReleases = [];

      for (const rel of targetReleases) {
        const allItems = rel.artifacts || [];
        totalArtifacts += allItems.length;
        const matched = allItems.filter((item) => matchesArtifact(item, rel.version));
        if (!matched.length) continue;
        totalVisible += matched.length;
        matchedReleases.push({ rel, matched });
      }

      const showAll = filters.version !== 'all' || Boolean(filters.query);
      const visibleReleases = showAll ? matchedReleases : matchedReleases.slice(0, releaseLimit);

      const bar = el('div', 'results-bar');
      bar.appendChild(
        el(
          'span',
          '',
          'Showing ' +
            totalVisible +
            ' of ' +
            totalArtifacts +
            ' artifacts across ' +
            matchedReleases.length +
            (matchedReleases.length === 1 ? ' release' : ' releases')
        )
      );
      resultsPane.appendChild(bar);

      if (!matchedReleases.length) {
        resultsPane.appendChild(el('div', 'empty-state', 'No artifacts match the active filters.'));
        return;
      }

      for (const { rel, matched } of visibleReleases) {
        const card = el('section', 'release-card');
        const rHead = el('div', 'release-head');
        const tGroup = el('div', 'release-title-group');
        tGroup.appendChild(el('h3', 'release-ver', 'v' + rel.version));
        tGroup.appendChild(
          el('span', rel.version === app.latest ? 'badge ok' : 'badge', rel.version === app.latest ? 'Latest' : 'Release')
        );
        if (rel.publishedAt) tGroup.appendChild(el('span', 'release-date', formatDate(rel.publishedAt)));
        rHead.appendChild(tGroup);

        if (rel.releaseUrl) {
          const link = el('a', 'ch-btn sm', 'Release notes');
          link.href = rel.releaseUrl;
          link.target = '_blank';
          link.rel = 'noopener noreferrer';
          rHead.appendChild(link);
        }
        card.appendChild(rHead);

        const rows = el('div', 'artifact-rows');
        for (const item of matched) rows.appendChild(renderArtifactRow(item, false));
        card.appendChild(rows);
        resultsPane.appendChild(card);
      }

      if (!showAll && matchedReleases.length > visibleReleases.length) {
        const remaining = matchedReleases.length - visibleReleases.length;
        const moreBtn = el('button', 'ch-btn sm', 'Show older releases (' + remaining + ' more)');
        moreBtn.type = 'button';
        moreBtn.addEventListener('click', () => {
          releaseLimit += 5;
          renderResultsOnly();
        });
        resultsPane.appendChild(moreBtn);
      }
    }

    function renderAppView() {
      const wasFocused = document.activeElement === searchInput;
      const caret = searchInput.selectionStart;
      render();
      if (wasFocused) {
        const nextInput = els.stage.querySelector('.search-input');
        if (nextInput) {
          nextInput.focus();
          if (typeof caret === 'number') nextInput.setSelectionRange(caret, caret);
        }
      }
    }

    renderResultsOnly();
  }

  function render() {
    renderSidebar();
    renderBreadcrumbs();
    clear(els.stage);

    if (route.view === 'app') renderApp(route.app);
    else if (route.view === 'game') renderGame(route.section, route.game);
    else if (route.view === 'section') renderSection(route.section);
    else renderHome();
  }

  async function init() {
    els.menuOpen.addEventListener('click', () => setDrawerOpen(true));
    els.menuClose.addEventListener('click', () => setDrawerOpen(false));
    els.backdrop.addEventListener('click', () => setDrawerOpen(false));

    try {
      const res = await fetch('apps.json', { cache: 'no-cache' });
      if (!res.ok) throw new Error('HTTP ' + res.status);
      catalog = await res.json();
    } catch (err) {
      clear(els.stage);
      els.stage.appendChild(el('div', 'empty-state', 'Could not load apps.json (' + err.message + ').'));
      els.updatedAt.textContent = 'Catalog unavailable';
      return;
    }

    if (catalog.repository) {
      els.dockRepo.textContent = catalog.repository;
      els.repoLink.href = 'https://github.com/' + catalog.repository;
      els.releasesTopLink.href = 'https://github.com/' + catalog.repository + '/releases';
    }
    els.updatedAt.textContent = catalog.updatedAt
      ? 'Updated ' + formatDate(catalog.updatedAt)
      : 'Waiting for first release';

    route = readRoute();
    window.addEventListener('popstate', () => {
      route = readRoute();
      render();
    });

    render();
  }

  init();
})();
