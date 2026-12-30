'use strict';
/* Shared helpers for the admin page. Each admin-*.js file registers one tab.
   All server text is inserted with textContent, never as HTML. */
const Admin = (() => {
  const tabs = [];
  let current = null;
  let renderToken = 0;
  let showPage;
  const selected = new Map();
  const $ = id => document.getElementById(id);

  /** h('button', {class: 'btn', onclick: fn}, 'text', childNode) */
  function h(tag, props, ...children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(props || {})) {
      if (value === null || value === undefined || value === false) continue;
      if (key === 'class') node.className = value;
      else if (key.startsWith('on')) node.addEventListener(key.slice(2), value);
      else if (key in node && key !== 'list') node[key] = value;
      else node.setAttribute(key, value);
    }
    node.append(...children.flat(Infinity).filter(c => c !== null && c !== undefined && c !== false));
    return node;
  }

  function notice(text, error = false) {
    const box = $('notice');
    box.textContent = text;
    box.className = 'notice' + (error ? ' error' : '');
    box.hidden = !text;
  }

  async function api(path, method = 'GET', body) {
    const headers = {};
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const response = await Auth.fetch(path, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body)
    });
    const data = await response.json().catch(() => null);
    if (!response.ok) throw Object.assign(new Error(data?.message || '请求失败（HTTP ' + response.status + '）'),
      {httpStatus: response.status});
    return data;
  }

  /** Run an action from a button or form; show the result and refresh the tab. */
  async function run(action, success, control) {
    if (control) control.disabled = true;
    try {
      const result = await action();
      await refresh();
      if (success) notice(typeof success === 'function' ? success(result) : success);
    } catch (error) {
      notice(error.message, true);
    } finally {
      if (control) control.disabled = false;
    }
  }

  function field(label, control, hint, wide = false) {
    return h('label', {class: 'field' + (wide ? ' wide' : '')}, label, control, hint ? h('small', {}, hint) : null);
  }

  function select(options, value, props = {}) {
    const node = h('select', props, options.map(o => h('option', {value: String(o.value)}, o.label)));
    if (value !== undefined && value !== null) node.value = String(value);
    return node;
  }

  function checkbox(label, checked, props = {}) {
    const input = h('input', {type: 'checkbox', checked: Boolean(checked), ...props});
    return {node: h('label', {class: 'check'}, input, label), input};
  }

  /** A set of checkboxes; ids() returns the selected numeric ids. */
  function checklist(options, selected = []) {
    const chosen = new Set(selected.map(Number));
    const boxes = options.map(o => ({id: Number(o.value), ...checkbox(o.label, chosen.has(Number(o.value)))}));
    return {
      node: boxes.length ? h('div', {class: 'checks'}, boxes.map(b => b.node)) : h('p', {class: 'hint'}, '暂无可选项'),
      ids: () => boxes.filter(b => b.input.checked).map(b => b.id)
    };
  }

  function form(submitLabel, fields, submit, success) {
    const button = h('button', {class: 'btn primary', type: 'submit'}, submitLabel);
    return h('form', {
      class: 'form', onsubmit: event => {
        event.preventDefault();
        run(submit, success, button);
      }
    }, fields, h('div', {class: 'actions wide'}, button));
  }

  function panel(title, hint, ...content) {
    return h('section', {class: 'panel'}, h('h2', {}, title), hint ? h('p', {class: 'hint'}, hint) : null, content);
  }

  function table(headers, rows, empty) {
    if (!rows.length) return h('p', {class: 'empty'}, empty);
    return h('div', {class: 'table-wrap'}, h('table', {},
      h('thead', {}, h('tr', {}, headers.map(text => h('th', {}, text)))),
      h('tbody', {}, rows.map(row => h('tr', {}, row.map(cell => h('td', {}, cell === null || cell === undefined || cell === '' ? '—' : cell)))))));
  }

  const time = value => value ? String(value).replace('T', ' ').slice(0, 19) : '—';
  const tag = (text, kind = '') => h('span', {class: 'tag ' + kind}, text);
  const button = (label, onclick, kind = '') => h('button', {class: 'btn small ' + kind, type: 'button', onclick}, label);

  // Keep related actions on one page without stacking unrelated forms above long lists.
  // Panels stay mounted so switching sections preserves inputs and file selections.
  function organize(id, content) {
    const parts = [content].flat();
    if (!showPage || !parts.every(p => p?.matches?.('.panel'))) return parts;
    const layouts = {
      collector:[[2,'本机直连'],[0,'Windows 采集端',1],[3,'消息隔离']],
      archive:[[1,'保留与清理'],[2,'附件文件'],[0,'清空全部消息']],
      members:[[0,'成员名册',2],[1,'项目身份',3]],
      users:[[0,'账号列表'],[2,'新增账号'],[1,'修改密码']],
      mail:[[1,'收件箱'],[0,'邮箱管理',2]],
      meetings:[[1,'会议记录'],[0,'导入逐字稿']],
      knowledge:[[1,'公司与项目资料'],[2,'群文件'],[0,'上传资料'],[3,'检索状态']],
      tasks:[[0,'进行中'],[1,'添加待办'],...(parts[2] ? [[2,'已结束']] : [])],
      subscriptions:[[0,'提醒记录'],[1,'提醒规则',2]],
      ai:[[0,'助手设置'],[1,'回复任务']],reports:[[0,'报告'],[1,'定时设置']]
    };
    const layout = layouts[id];
    if (!layout || layout.some(([i,,j]) => !parts[i] || (j != null && !parts[j]))) return parts;
    const panels = layout.map(([i,,j]) => j == null ? [parts[i]] : [parts[i],parts[j]]);
    // If a page adds conditional sections, never hide an unclassified one.
    const rest = parts.filter(p => !panels.flat().includes(p));
    const bar = h('div',{class:'ws-switch',role:'group','aria-label':'页面分区'});
    function selectSection(n) {
      selected.set(id,n);
      panels.forEach((group,i) => {
        bar.children[i].setAttribute('aria-pressed',String(i === n));
        group.forEach(panel => panel.hidden = i !== n);
      });
    }
    layout.forEach(([,label],i) => bar.append(h('button',{type:'button',onclick:() => selectSection(i)},label)));
    selectSection(selected.get(id) || 0);
    return [bar,...panels.flat(),...rest];
  }

  async function refresh() {
    const token = ++renderToken;
    const tab = tabs.find(t => t.id === current);
    if (!showPage) for (const node of $('tabs').children) {
      if (node.dataset.id === current) node.setAttribute('aria-current', 'page');
      else node.removeAttribute('aria-current');
    }
    try {
      const content = await tab.render();
      if (token === renderToken) $('view').replaceChildren(...organize(tab.id,content));
    } catch (error) {
      if (token !== renderToken) return;
      $('view').replaceChildren(h('p', {class: 'empty'}, '内容没有加载成功。'), button('重新加载', () => open(current)));
      notice(error.message, true);
    }
  }

  function open(id) {
    current = id;
    history.replaceState(null, '', '#' + id);
    if (showPage) {
      showPage(id);
      $('view').replaceChildren(h('p',{class:'ws-loading',role:'status'},'正在加载…'));
    }
    notice('');
    return refresh();
  }

  function start() {
    if (typeof Workspace !== 'undefined') {
      const route = () => tabs.find(t => t.id === location.hash.slice(1))?.id || tabs[0].id;
      showPage = Workspace.mount(route(),tabs);
      const refreshButton = button('刷新', () => open(current));
      refreshButton.prepend(Workspace.icon('refresh'));
      $('pageActions').append(refreshButton);
      window.addEventListener('hashchange', () => open(route()));
      return open(route());
    }
    $('tabs').replaceChildren(...tabs.map(t => h('button', {type: 'button', 'data-id': t.id, onclick: () => open(t.id)}, t.title)));
    $('logoutBtn').onclick = () => Auth.logout();
    const wanted = location.hash.slice(1);
    open(tabs.some(t => t.id === wanted) ? wanted : tabs[0].id);
  }

  return {
    h, api, run, notice, field, select, checkbox, checklist, form, panel, table, time, tag, button, refresh, start,
    addTab: tab => tabs.push(tab)
  };
})();
