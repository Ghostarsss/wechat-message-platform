'use strict';
Admin.addTab({
  id: 'members', title: '成员身份',
  async render() {
    const {h, api, field, select, form, panel, table, time} = Admin;
    const [data, groups, projects] = await Promise.all([
      api('/api/admin/members'), api('/api/admin/groups'), api('/api/admin/projects')]);
    const accounts = [...new Set(groups.map(g => g.accountId))];
    const label = m => (m.displayName || '未命名') + '（' + m.wechatId + '）';

    const account = select(accounts.map(a => ({value: a, label: a})), undefined, {required: true});
    const wechatId = h('input', {required: true, maxLength: 191, placeholder: 'wxid_...'});
    const name = h('input', {maxLength: 255});
    const memberForm = form('保存成员', [
      field('采集账号', account, '登录 WeRC 的机器人账号，不是成员自己的账号。'),
      field('成员微信 ID', wechatId, '从消息详情的“发送人”复制，不要根据昵称猜测。'),
      field('显示名称', name)
    ], () => api('/api/admin/members', 'POST', {accountId: account.value, wechatId: wechatId.value, displayName: name.value}), '成员已保存');

    const member = select(data.members.map(m => ({value: m.id, label: label(m)})), undefined, {required: true});
    const project = select(projects.map(p => ({value: p.id, label: p.name})), undefined, {required: true});
    const role = h('input', {required: true, maxLength: 32, pattern: '[a-z][a-z0-9_]*', placeholder: 'customer / supervisor / manager'});
    const from = h('input', {type: 'datetime-local'});
    const until = h('input', {type: 'datetime-local'});
    const roleForm = form('分配身份', [
      field('成员', member), field('项目', project), field('身份代码', role),
      field('开始时间', from, '留空表示不限'), field('结束时间', until, '留空表示不限')
    ], () => api('/api/admin/roles', 'POST', {
      memberId: Number(member.value), projectId: Number(project.value), role: role.value,
      validFrom: from.value || null, validUntil: until.value || null
    }), '身份已分配');

    return [
      panel('成员', '相同账号和微信 ID 再次保存会更新显示名称。',
        table(['显示名称', '微信 ID', '采集账号'], data.members.map(m => [m.displayName, m.wechatId, m.accountId]), '还没有登记成员。')),
      panel('项目身份', null,
        table(['项目', '成员', '身份', '开始', '结束'], data.roles.map(r => [
          r.projectName, label(r), r.roleCode, r.validFrom ? time(r.validFrom) : '不限', r.validUntil ? time(r.validUntil) : '不限']), '还没有分配身份。')),
      panel('登记成员', accounts.length ? null : '请先在“群与项目”登记群聊。', memberForm),
      panel('分配项目身份', data.members.length && projects.length ? null : '需要先登记成员并创建项目。', roleForm)
    ];
  }
});
