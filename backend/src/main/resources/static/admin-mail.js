'use strict';
Admin.addTab({
  id: 'mail', title: '邮件',
  async render() {
    const {h, api, run, notice, field, select, form, panel, table, time, tag, button} = Admin;
    const [accounts, projects, mails] = await Promise.all([api('/api/admin/mail/accounts'), api('/api/admin/projects'), api('/api/admin/mail/messages')]);
    const input = (props = {}) => h('input', {required: true, maxLength: 255, ...props});
    const name = input({maxLength: 128});
    const host = input({placeholder: 'imap.example.com'});
    const port = input({type: 'number', min: 1, max: 65535, value: '993'});
    const username = input({autocomplete: 'off'});
    const password = input({type: 'password', maxLength: 500, autocomplete: 'new-password'});
    const folder = input({value: 'INBOX'});
    const since = input({type: 'date'});
    const project = select([{value: '', label: '不指定'}, ...projects.map(p => ({value: p.id, label: p.name}))]);
    const create = form('连接并保存', [field('名称', name), field('IMAP 服务器', host), field('端口', port), field('登录名', username),
      field('专用密码或授权码', password, '加密保存，不会再次显示。请使用邮箱提供的专用密码，不要填登录密码。'), field('文件夹', folder),
      field('从哪天开始收取', since), field('归属项目', project)], () => api('/api/admin/mail/accounts', 'POST', {name: name.value, host: host.value.trim(),
      port: Number(port.value), username: username.value, password: password.value, folder: folder.value, since: since.value + 'T00:00:00',
      projectId: project.value ? Number(project.value) : null}), '已连接，稍后开始收取');
    const rows = accounts.map(a => [a.name, a.username, a.folder, a.projectName, a.messageCount,
      a.lastError ? h('span', {}, tag('异常', 'bad'), ' ' + a.lastError) : tag(a.enabled ? '收取中' : '已停止', a.enabled ? 'ok' : 'warn'), time(a.lastSyncAt),
      h('div', {class: 'actions'}, button(a.enabled ? '停止' : '恢复', e => run(() => api('/api/admin/mail/accounts/' + a.id + '/enabled', 'PUT', {enabled: !a.enabled}), '已保存', e.target)),
        button('删除', e => { if (confirm('将删除这个连接和已收取的 ' + a.messageCount + ' 封邮件，邮箱里的原件不受影响。确定？'))
          run(() => api('/api/admin/mail/accounts/' + a.id, 'DELETE'), '已删除', e.target); }, 'danger'))]);
    const card = m => h('details', {class: 'item'}, h('summary', {}, (m.subject || '无主题') + ' · ' + m.sender + ' · ' + time(m.sentAt)),
      h('div', {class: 'meta'}, [m.accountName, m.projectName, '收件人：' + m.recipients, m.attachments.length && '附件：' + m.attachments.join('、')].filter(Boolean).join(' · ')),
      h('p', {class: 'body-text'}, m.body), m.quoted ? h('details', {}, h('summary', {}, '引用的历史邮件'), h('p', {class: 'body-text'}, m.quoted)) : null);
    const list = h('div', {}, mails.length ? mails.map(card) : h('p', {class: 'empty'}, '还没有邮件。'));
    const keyword = h('input', {maxLength: 200, 'aria-label': '标题或发件人', placeholder: '标题或发件人'});
    const find = button('查找', async () => {
      try {
        const found = await api('/api/admin/mail/messages?keyword=' + encodeURIComponent(keyword.value));
        list.replaceChildren(...(found.length ? found.map(card) : [h('p', {class: 'empty'}, '没有找到。')]));
      } catch (error) { notice(error.message, true); }
    });
    return [panel('邮箱', '只读收取，每 2 分钟检查一次。不会发信，也不会改变邮箱里的已读状态。',
      table(['名称', '账号', '文件夹', '项目', '邮件数', '状态', '最近同步', ''], rows, '还没有连接邮箱。')),
      panel('最近的邮件', '显示最近 50 封。邮件只供后台查看，不会用于群回复。正文也可以在“查找与提问”中搜索。', h('div', {class: 'actions'}, keyword, find), list),
      panel('连接邮箱', '适用于支持 IMAP 和专用密码的邮箱。Microsoft 365 等只允许 OAuth 登录的邮箱暂不支持。', create)];
  }
});
