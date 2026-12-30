'use strict';
/* 登录状态与请求封装，消息总览和管理后台共用。
   登录凭据是 HttpOnly Cookie，脚本读不到；修改操作另带 CSRF 令牌。 */
const Auth = (() => {
  document.head.append(Object.assign(document.createElement('link'), {rel: 'stylesheet', href: 'access.css'}));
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

  // Only fixed artwork lives in the template; account and server data always use textContent.
  function artwork() {
    const box = document.createElement('div');
    box.className = 'access-art';
    box.innerHTML = `
      <div class="access-brand"><svg viewBox="0 0 36 36" aria-hidden="true"><rect width="36" height="36" rx="11" fill="#315ce8"/><path fill="#a9c7ff" d="M14 18a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v3a6 6 0 0 1-3 5.2V30l-5-3h-2a6 6 0 0 1-6-6Z"/><path fill="white" d="M6 13a6 6 0 0 1 6-6h6a6 6 0 0 1 6 6v3a6 6 0 0 1-6 6h-4l-5 3v-3.8A6 6 0 0 1 6 16Z"/><path stroke="#315ce8" stroke-width="2" stroke-linecap="round" d="M11 14.5h8"/></svg>群信<span>消息工作台</span></div>
      <svg class="access-scene" viewBox="0 0 440 410" aria-hidden="true" fill="none">
        <defs>
          <linearGradient id="wing" x1="0" y1="0" x2=".7" y2="1"><stop stop-color="#89b9ff"/><stop offset="1" stop-color="#3564f4"/></linearGradient>
          <linearGradient id="fold" x1="0" y1="0" x2="1" y2="1"><stop stop-color="#578bff"/><stop offset="1" stop-color="#2347c8"/></linearGradient>
          <pattern id="dots" width="18" height="18" patternUnits="userSpaceOnUse"><circle cx="1.5" cy="1.5" r="1.1" fill="#89a9e6"/></pattern>
        </defs>
        <path fill="url(#dots)" opacity=".43" d="M0 0h440v410H0z"/>
        <g transform="rotate(-22 220 210)" stroke="#fff"><ellipse cx="220" cy="210" rx="248" ry="126"/><ellipse cx="220" cy="210" rx="208" ry="95"/></g>
        <path d="M-20 330C59 370 197 309 130 266S38 338 148 307Q210 291 220 219" stroke="#6e92e7" stroke-width="2" stroke-dasharray="5 7" stroke-linecap="round"/>
        <g class="access-plane">
          <path d="M95 166L357 72 277 272 219 223 183 255 169 195Z" fill="url(#wing)"/>
          <path d="M169 195L357 72 202 207 183 255Z" fill="#1c41b2"/>
          <path d="M183 255L202 207 227 224Z" fill="#85aeff"/>
          <path d="M202 207L357 72 277 272Z" fill="url(#fold)"/>
          <path d="M95 166L357 72 169 195Z" fill="url(#wing)"/>
          <path d="M169 195L357 72 202 207" stroke="white" stroke-opacity=".8" stroke-width="1.6"/>
        </g>
        <g transform="translate(49 83) rotate(-10)" class="access-float"><rect width="73" height="45" rx="15" fill="white"/><path d="M15 40v15l19-15" fill="white"/><path stroke="#7395ff" stroke-width="7" stroke-linecap="round" d="M23 23h.1m13 0h.1m13 0h.1"/></g>
        <g transform="translate(267 302) rotate(8)" class="access-float"><rect width="135" height="58" rx="16" fill="white"/><circle cx="28" cy="29" r="15" fill="#daf6ee"/><path d="M21 29l5 5 9-10" stroke="#17af88" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/><path d="M56 23h57m-57 13h36" stroke="#c5d9ff" stroke-width="6" stroke-linecap="round"/></g>
        <path d="M213 26l4 12 12 4-12 4-4 12-4-12-12-4 12-4zm159 181 3 9 9 3-9 3-3 9-3-9-9-3 9-3z" fill="#6992ff"/><circle cx="64" cy="223" r="6" fill="#7edac8"/><circle cx="193" cy="355" r="5" fill="#769bfb"/>
      </svg>`;
    return box;
  }

  function input(label, props) {
    const wrap = document.createElement('div');
    wrap.className = 'access-field';
    const control = Object.assign(document.createElement('input'), {required: true, ...props});
    wrap.append(Object.assign(document.createElement('label'), {htmlFor: control.id, textContent: label}), control);
    if (control.id === 'accessPassword') {
      const reveal = Object.assign(document.createElement('button'), {type: 'button', textContent: '显示'});
      reveal.onclick = () => {
        control.type = control.type === 'password' ? 'text' : 'password';
        reveal.textContent = control.type === 'password' ? '显示' : '隐藏';
      };
      wrap.append(reveal);
    }
    return {wrap, control};
  }

  /** 显示登录框，登录成功后完成。多个请求同时失效时只显示一个。 */
  function login() {
    if (pending) return pending;
    pending = new Promise(resolve => {
      const dialog = document.createElement('dialog');
      dialog.className = 'access-dialog';
      dialog.setAttribute('aria-labelledby', 'accessTitle');
      const setup = Boolean(me?.setupRequired);
      const form = document.createElement('form');
      const title = Object.assign(document.createElement('h2'),
        {id: 'accessTitle', textContent: setup ? '创建管理员' : '欢迎回来'});
      const hint = Object.assign(document.createElement('p'), {className: 'access-hint', textContent: setup
        ? (me.setupAvailable ? '首次使用，请填写服务端的 APP_API_TOKEN，并设置登录名和密码。'
          : '服务端还没有设置 APP_API_TOKEN。请设置后重启服务，再来创建管理员。') : '登录群信，继续处理消息和待办。'});
      const token = input('APP_API_TOKEN', {id: 'accessToken', type: 'password', autocomplete: 'off', placeholder: '输入服务端令牌'});
      const username = input('登录名', {id: 'accessUser', autocomplete: 'username', maxLength: 64, placeholder: '输入登录名'});
      const password = input(setup ? '密码（至少 10 个字符）' : '密码',
        {id: 'accessPassword', type: 'password', autocomplete: setup ? 'new-password' : 'current-password', placeholder: setup ? '设置登录密码' : '输入密码'});
      const error = Object.assign(document.createElement('p'), {role: 'alert'});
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
      dialog.append(artwork(), form);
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
