'use strict';
/* Shared helpers for the admin page. Each admin-*.js file registers one tab.
   All server text is inserted with textContent, never as HTML. */
const Admin = (() => {
  const tabs = [];
  let current = null;
  let renderToken = 0;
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
    const token = localStorage.getItem('apiToken');
    if (token) headers['X-Api-Token'] = token;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const response = await fetch(path, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body)
    });
    const data = await response.json().catch(() => null);
    if (response.status === 401) throw new Error('API Token 缺失或不正确，请点击右上角重新填写');
    if (!response.ok) throw new Error(data?.message || '请求失败（HTTP ' + response.status + '）');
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

  async function refresh() {
    const token = ++renderToken;
    const tab = tabs.find(t => t.id === current);
    for (const node of $('tabs').children) {
      if (node.dataset.id === current) node.setAttribute('aria-current', 'page');
      else node.removeAttribute('aria-current');
    }
    try {
      const content = await tab.render();
      if (token === renderToken) $('view').replaceChildren(...[content].flat());
    } catch (error) {
      if (token !== renderToken) return;
      $('view').replaceChildren(h('p', {class: 'empty'}, '内容没有加载成功。'), button('重新加载', () => open(current)));
      notice(error.message, true);
    }
  }

  function open(id) {
    current = id;
    history.replaceState(null, '', '#' + id);
    notice('');
    return refresh();
  }

  function start() {
    $('tabs').replaceChildren(...tabs.map(t => h('button', {type: 'button', 'data-id': t.id, onclick: () => open(t.id)}, t.title)));
    $('tokenBtn').onclick = () => {
      const token = prompt('请输入服务端配置的 APP_API_TOKEN。Token 仅保存在当前浏览器。', localStorage.getItem('apiToken') || '');
      if (token === null) return;
      if (token.trim()) localStorage.setItem('apiToken', token.trim());
      else localStorage.removeItem('apiToken');
      notice('');
      refresh();
    };
    const wanted = location.hash.slice(1);
    open(tabs.some(t => t.id === wanted) ? wanted : tabs[0].id);
  }

  return {
    h, api, run, notice, field, select, checkbox, checklist, form, panel, table, time, tag, button, refresh, start,
    addTab: tab => tabs.push(tab)
  };
})();
