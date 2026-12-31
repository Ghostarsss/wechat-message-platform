'use strict';
// Shared navigation for the inbox and admin pages. Route IDs remain bookmarkable.
const Workspace = (() => {
  const sections = [
    ['消息中心', {overview:'消息总览', timeline:'会话时间线', compose:'发送消息', moments:'朋友圈', history:'历史导入', outbox:'审核发送'}],
    ['团队协作', {crm:'客户档案', groups:'群与项目', members:'成员身份', tasks:'待办', meetings:'会议', mail:'邮件'}],
    ['知识与智能', {search:'查找与提问', knowledge:'资料', wiki:'项目结论', reports:'日报周报', ai:'AI 助手', subscriptions:'自动提醒'}],
    ['系统管理', {collector:'采集状态', archive:'归档清理', audit:'操作记录', users:'账号'}]
  ];
  const paths = {
    crm:'M3 21V4h12v17M15 9h6v12M1 21h22M7 8h4M7 12h4M7 16h4',
    message:'M5 4h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H9l-6 3V6a2 2 0 0 1 2-2M8 9h8M8 13h5',
    timeline:'M12 3a9 9 0 1 0 9 9 9 9 0 0 0-9-9M12 7v5l3 2',
    moments:'M3 12a9 9 0 1 0 18 0 9 9 0 1 0-18 0M3 12h18M12 3q-9 9 0 18 9-9 0-18',
    history:'M4 15v4q0 2 2 2h12q2 0 2-2v-4M12 3v12m-5-5 5 5 5-5',
    outbox:'M3 10 21 3l-7 18-4-7-7-4ZM10 14 21 3',
    compose:'M12 5H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-7M17 3l4 4-10 10-5 1 1-5Z',
    groups:'M3 7h7l2 2h9v9q0 2-2 2H5q-2 0-2-2V7ZM3 8V5h7l2 2h7',
    members:'M8 4a3.5 3.5 0 1 0 .1 0M2 20v-2a6 5 0 0 1 12 0v2M15 4a3.5 3.5 0 0 1 0 7m2 3q5 1 5 6',
    tasks:'M19 11v8H4V4h11M9 10l3 3 9-9',meetings:'M3 6h12v12H3ZM15 10l6-3v10l-6-3',
    mail:'M3 5h18v14H3ZM3 6l9 7 9-7',search:'M18 10.5a7.5 7.5 0 1 0-15 0 7.5 7.5 0 1 0 15 0ZM16 16l5 5',
    knowledge:'M3 5q4-2 9 1 5-3 9-1v14q-4-2-9 1-5-3-9-1ZM12 6v14',wiki:'M5 3h14v18l-7-5-7 5ZM9 9l2 2 4-4',
    reports:'M4 3v17h17M9 15v-4m5 4V5m5 10V9',ai:'M10 3q1 9 9 10-8 1-9 9-1-8-8-9 7-1 8-10ZM19 2v6m-3-3h6',
    subscriptions:'M5 10a7 7 0 0 1 14 0q0 5 2 7H3q2-2 2-7ZM10 20q2 2 4 0',collector:'M2 12h5l3-8 4 16 3-8h5',
    archive:'M3 4h18v5H3ZM5 9v11h14V9m-9 4h4',audit:'M5 3h10l4 4v14H5ZM9 9h3m-3 4h6m-6 4h5',
    users:'M12 3a4 4 0 1 0 .1 0M4 21a8 7 0 0 1 16 0Z',logout:'M10 4H4v16h6M9 12h12m-5-5 5 5-5 5',
    refresh:'M20 10a8 8 0 1 0-1 7M20 4v6h-6',filter:'M3 5h18l-7 8v6l-4 2v-8Z',close:'M6 6l12 12M6 18 18 6',
    chevron:'M9 5l7 7-7 7',menu:'M3 6h18M3 12h18M3 18h18',collapse:'M3 4h18v16H3ZM9 4v16m7-11-3 3 3 3'
  };
  function icon(name) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg','svg');
    const path = document.createElementNS(svg.namespaceURI,'path');
    path.setAttribute('d', paths[name] || paths.message);
    for (const [k,v] of Object.entries({viewBox:'0 0 24 24',width:18,height:18,fill:'none',stroke:'currentColor','stroke-width':1.7,'stroke-linejoin':'round','stroke-linecap':'round','aria-hidden':true})) svg.setAttribute(k,v);
    svg.append(path);
    return svg;
  }
  const el = (tag, cls, ...children) => {
    const node = document.createElement(tag);
    node.className = cls;
    node.append(...children);
    return node;
  };
  const links = new Map();
  const narrow = matchMedia('(max-width: 900px)');
  function mount(active, tabs = []) {
    const body = document.body;
    body.classList.add('work-shell');
    const button = (glyph, title) => {
      const b = el('button','ws-btn',icon(glyph));
      b.title = title;
      b.setAttribute('aria-label',title);
      return b;
    };
    const menu = button('menu','打开导航');
    const toggle = button('collapse','收起或展开导航');
    const close = button('close','关闭导航');
    const logout = button('logout','退出登录');
    logout.id = 'logoutBtn';
    logout.onclick = () => Auth.logout();
    const brand = el('a','ws-brand',el('span','ws-symbol',icon('message')),el('strong','','群信'),el('small','','消息工作台'));
    brand.href = 'index.html';
    const nav = el('nav','ws-nav');
    nav.id = 'tabs';
    nav.setAttribute('aria-label','工作台导航');
    const find = el('button','ws-find',icon('search'),el('span','','搜索功能'),el('kbd','','Ctrl K'));
    find.title = '搜索功能 (Ctrl K)';
    const user = el('a','ws-user',el('span','ws-avatar','管'),el('span','','我的账号'));
    user.href = 'admin.html#users';
    user.title = '我的账号';
    const side = el('aside','ws-side',el('div','ws-brandbar',brand,close),find,nav,el('div','ws-foot',user,logout));
    const mask = el('div','ws-mask');
    const title = el('h1','ws-title');
    const section = el('span','ws-section');
    const actions = el('div','ws-actions');
    actions.id = 'pageActions';
    const header = el('header','ws-head',menu,toggle,section,icon('chevron'),title,actions);
    const main = document.getElementById('workspace');
    body.prepend(side,mask,header);
    const all = sections.map(([label,items]) => [label,{...items}]);
    for (const t of tabs) {
      const group = all.find(([,items]) => Object.hasOwn(items,t.id)) || all.at(-1);
      group[1][t.id] = t.title;
    }
    for (const [label,items] of all) {
      const group = el('div','ws-group',el('div','ws-label',label));
      for (const [id,text] of Object.entries(items)) {
        const link = el('a','ws-link',icon(id),el('span','',text));
        link.dataset.id = id;
        link.href = id === 'overview' ? 'index.html' : (tabs.length ? '#' : 'admin.html#') + id;
        link.title = text;
        links.set(id,{label,text,link});
        group.append(link);
      }
      nav.append(group);
    }
    function mobile(open) {
      body.classList.toggle('ws-open',open);
      menu.setAttribute('aria-expanded',String(open));
      side.inert = narrow.matches && !open;
      header.inert = main.inert = open;
      if (open) close.focus();
    }
    menu.onclick = () => mobile(true);
    close.onclick = mask.onclick = () => { mobile(false); menu.focus(); };
    nav.onclick = user.onclick = e => { if (e.target.closest('a')) mobile(false); };
    narrow.addEventListener('change',() => mobile(false));
    mobile(false);
    body.classList.toggle('ws-mini',localStorage.getItem('qx:compact') === '1');
    toggle.onclick = () => localStorage.setItem('qx:compact',body.classList.toggle('ws-mini') ? '1' : '0');
    const search = el('dialog','ws-palette');
    search.setAttribute('aria-label','搜索功能');
    const input = el('input','');
    input.placeholder = '搜索页面或功能…';
    input.setAttribute('aria-label','搜索功能');
    const done = button('close','关闭搜索');
    done.onclick = () => search.close();
    const results = el('div','ws-hits');
    search.append(el('div','ws-query',icon('search'),input,done),results);
    body.append(search);
    const aliases = {history:'恢复 历史消息 文件导入 补读',archive:'删除 清空 附件',users:'密码 登录',groups:'群聊 登记',outbox:'发送 审核',collector:'隔离 连接',knowledge:'知识库 文件',ai:'机器人 回复'};
    input.oninput = () => {
      results.replaceChildren();
      for (const [id,{label,text,link}] of links) {
        if (!(label+text+(aliases[id] || '')).toLowerCase().includes(input.value.trim().toLowerCase())) continue;
        const hit = link.cloneNode(true);
        hit.removeAttribute('aria-current');
        hit.append(el('small','',label));
        hit.onclick = () => { search.close(); mobile(false); };
        results.append(hit);
      }
      if (!results.childElementCount) results.append(el('p','empty','没有匹配的功能'));
    };
    find.onclick = () => { input.value=''; input.oninput(); search.showModal(); input.focus(); };
    search.onkeydown = e => {
      if (e.key === 'Enter' && e.target === input) results.querySelector('a')?.click();
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        const rows = [input,...results.querySelectorAll('a')];
        rows[(rows.indexOf(e.target)+(e.key === 'ArrowDown'?1:-1)+rows.length)%rows.length].focus();
      }
    };
    document.addEventListener('keydown', e => {
      if (document.querySelector('dialog[open]')) return;
      if (e.key === 'Escape' && body.classList.contains('ws-open')) close.click();
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); find.click(); }
    });
    const show = id => {
      const item = links.get(id);
      for (const {link} of links.values()) link.removeAttribute('aria-current');
      item.link.setAttribute('aria-current','page');
      section.textContent = item.label;
      title.textContent = item.text;
      document.title = item.text + ' · 群信';
      main.dataset.page = id;
      const y = item.link.offsetTop - nav.scrollTop;
      if (y < 0 || y + 42 > nav.clientHeight) nav.scrollTop = item.link.offsetTop - nav.clientHeight / 2;
      window.scrollTo(0,0);
    };
    show(active);
    // Reuse the session already loaded by the page instead of issuing another login request.
    const name = () => {
      const me = Auth.user();
      if (!me?.authenticated) return;
      const text = me.displayName || me.username || '管理员';
      user.firstChild.textContent = text.slice(0,1).toUpperCase();
      user.lastChild.textContent = text;
    };
    name();
    new MutationObserver(name).observe(main,{childList:true,subtree:true});
    return show;
  }
  return {mount,icon};
})();
