'use strict';
/* 登录状态与请求封装，消息总览和管理后台共用。
   登录凭据是 HttpOnly Cookie，脚本读不到；修改操作另带 CSRF 令牌。 */
const Auth = (() => {
  let me = null;
  let pending = null;
  // 旧版本把长期令牌存在浏览器里，升级后主动清除。
  localStorage.removeItem('apiToken');

  async function json(response) {
    const data = await response.json().catch(() => null);
    if (!response.ok) throw new Error(data?.message || '请求失败（HTTP ' + response.status + '）');
    return data;
  }

  async function post(path, body, headers = {}) {
    return json(await fetch(path, {
      method: 'POST', headers: {'Content-Type': 'application/json', ...headers}, body: JSON.stringify(body)
    }));
  }

  async function load() {
    me = await json(await fetch('/api/auth/me'));
    return me;
  }

  function input(label, props) {
    const wrap = document.createElement('label');
    const control = Object.assign(document.createElement('input'), {required: true, ...props});
    Object.assign(control.style, {display: 'block', width: '100%', margin: '4px 0 12px', padding: '8px 10px',
      border: '1px solid #d5dbe6', borderRadius: '8px', boxSizing: 'border-box'});
    wrap.append(label, control);
    return {wrap, control};
  }

  /** 显示登录框，登录成功后完成。多个请求同时失效时只显示一个。 */
  function login() {
    if (pending) return pending;
    pending = new Promise(resolve => {
      const dialog = document.createElement('dialog');
      Object.assign(dialog.style, {border: '0', borderRadius: '14px', padding: '24px', width: 'min(360px, 90vw)',
        boxShadow: '0 20px 60px #1720334d', font: '14px/1.6 -apple-system,"Segoe UI","Microsoft YaHei",sans-serif'});
      const setup = Boolean(me?.setupRequired);
      const form = document.createElement('form');
      const title = Object.assign(document.createElement('h2'),
        {textContent: setup ? '创建管理员' : '登录微信机器人管理后台'});
      Object.assign(title.style, {fontSize: '18px', margin: '0 0 12px'});
      const hint = Object.assign(document.createElement('p'), {textContent: setup
        ? (me.setupAvailable ? '首次使用，请填写服务端的 APP_API_TOKEN，并设置登录名和密码。'
          : '服务端还没有设置 APP_API_TOKEN。请设置后重启服务，再来创建管理员。') : ''});
      Object.assign(hint.style, {color: '#667085', margin: '0 0 12px'});
      const token = input('APP_API_TOKEN', {type: 'password', autocomplete: 'off'});
      const username = input('登录名', {autocomplete: 'username', maxLength: 64});
      const password = input(setup ? '密码（至少 10 个字符）' : '密码',
        {type: 'password', autocomplete: setup ? 'new-password' : 'current-password'});
      const error = Object.assign(document.createElement('p'), {role: 'alert'});
      Object.assign(error.style, {color: '#b83a42', margin: '0 0 10px'});
      const submit = Object.assign(document.createElement('button'),
        {className: 'btn primary', textContent: setup ? '创建并登录' : '登录',
          disabled: setup && !me.setupAvailable});
      form.append(title, hint, ...(setup ? [token.wrap] : []), username.wrap, password.wrap, error, submit);
      form.onsubmit = async event => {
        event.preventDefault();
        submit.disabled = true;
        error.textContent = '';
        try {
          const body = {username: username.control.value.trim(), password: password.control.value};
          if (setup) await post('/api/auth/setup', body, {'X-Api-Token': token.control.value.trim()});
          await post('/api/auth/login', body);
          await load();
          if (!me.authenticated) {
            throw new Error(location.protocol === 'http:'
              ? '登录信息没有保存。当前是 HTTP 访问，请改用 HTTPS，或在服务端设置 APP_COOKIE_SECURE=false。'
              : '登录信息没有保存，请检查浏览器是否禁用了 Cookie。');
          }
          dialog.close();
          dialog.remove();
          pending = null;
          resolve(me);
        } catch (e) {
          error.textContent = e.message;
        } finally {
          submit.disabled = false;
        }
      };
      // 未登录时没有可用内容，因此不允许用 Esc 关闭。
      dialog.oncancel = event => event.preventDefault();
      dialog.append(form);
      document.body.append(dialog);
      dialog.showModal();
    });
    return pending;
  }

  async function ready() {
    if (!me) await load();
    const user = me.authenticated ? me : await login();
    // 普通成员只有个人待办，其他页面没有可用内容。
    if (user.role === 'MEMBER' && !location.pathname.endsWith('/tasks.html')) {
      location.replace('tasks.html');
      return new Promise(() => {});
    }
    return user;
  }

  /** 与 fetch 相同，自动处理登录失效和 CSRF。 */
  async function request(path, options = {}) {
    await ready();
    const send = () => {
      const method = (options.method || 'GET').toUpperCase();
      return fetch(path, {...options, headers: {...(options.headers || {}),
        ...(method === 'GET' ? {} : {'X-CSRF-TOKEN': me.csrfToken})}});
    };
    let response = await send();
    if (response.status === 401) {
      await load();
      if (!me.authenticated) await login();
      response = await send();
    }
    return response;
  }

  async function logout() {
    await request('/api/auth/logout', {method: 'POST'});
    location.reload();
  }

  return {ready, fetch: request, logout, user: () => me};
})();
