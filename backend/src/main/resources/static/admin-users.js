'use strict';
Admin.addTab({
  id: 'users', title: '账号',
  async render() {
    const {h, api, run, field, select, form, panel, table, tag, button, time} = Admin;
    const users = await api('/api/admin/users');
    const password = props => h('input', {type: 'password', required: true, minLength: 10, maxLength: 72,
      autocomplete: 'new-password', ...props});

    const current = password({minLength: 1, autocomplete: 'current-password'});
    const next = password();
    const own = form('修改密码', [field('当前密码', current), field('新密码', next, '至少 10 个字符。修改后其他设备需要重新登录。')],
      async () => {
        await api('/api/auth/password', 'POST', {current: current.value, next: next.value});
        location.reload();
      });

    const username = h('input', {required: true, maxLength: 64, autocomplete: 'off'});
    const displayName = h('input', {maxLength: 128});
    const initial = password();
    const role = select([{value: 'ADMIN', label: '管理员'}, {value: 'MEMBER', label: '普通成员'}], 'MEMBER');
    const create = form('新增账号', [field('登录名', username), field('显示名称', displayName),
      field('初始密码', initial, '至少 10 个字符。'),
      field('角色', role, '普通成员只能查看自己的待办，不能查看聊天和管理内容。')],
      () => api('/api/admin/users', 'POST', {username: username.value, displayName: displayName.value,
        password: initial.value, role: role.value}), '账号已创建');

    const rows = users.map(user => {
      const reset = password({'aria-label': '新密码', placeholder: '新密码'});
      return [user.username, user.displayName, user.role === 'ADMIN' ? '管理员' : '普通成员',
        tag(user.enabled ? '可用' : '已停用', user.enabled ? 'ok' : 'warn'), time(user.createdAt),
        h('div', {class: 'actions'}, reset,
          button('重设密码', e => {
            if (!reset.reportValidity()) return;
            run(() => api('/api/admin/users/' + user.id + '/password', 'PUT', {password: reset.value}),
              '密码已重设，该账号需要重新登录', e.target);
          }),
          button(user.enabled ? '停用' : '启用', e => run(
            () => api('/api/admin/users/' + user.id + '/enabled', 'PUT', {enabled: !user.enabled}),
            user.enabled ? '账号已停用' : '账号已启用', e.target)))];
    });
    return [
      panel('账号', null, table(['登录名', '名称', '角色', '状态', '创建时间', ''], rows, '还没有账号。')),
      panel('修改我的密码', null, own),
      panel('新增账号', null, create)
    ];
  }
});
