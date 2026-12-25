'use strict';
Admin.addTab({
  id: 'subscriptions', title: '自动提醒',
  async render() {
    const {h, api, run, field, select, checkbox, form, panel, table, time, tag, button} = Admin;
    const names = {DOCUMENT_CHANGE: '表格更新比较', KEYWORD_ALERT: '关键词提醒'};
    const states = {DONE: ['已处理', 'ok'], FAILED: ['失败', 'bad'], SKIPPED: ['已跳过', 'warn']};
    const [{items, runs}, groups] = await Promise.all([api('/api/admin/subscriptions'), api('/api/admin/groups')]);
    const template = select(Object.entries(names).map(([value, label]) => ({value, label})));
    const group = select(groups.map(g => ({value: g.id, label: g.displayName})), null, {required: true});
    const limit = h('input', {type: 'number', min: 1, max: 200, value: '20', required: true});
    const keyColumn = h('input', {maxLength: 100, placeholder: '自动识别'});
    const draft = checkbox('有变化时生成一条待审核的群回复', false);
    const keywords = h('input', {maxLength: 500, placeholder: '延期，变更，费用'});
    const fileFields = [field('业务编号列', keyColumn), h('div', {class: 'checks'}, draft.node)];
    const wordField = field('关键词', keywords, '用逗号分隔，最多 20 个。', true);
    const show = () => { fileFields.forEach(f => { f.hidden = template.value !== 'DOCUMENT_CHANGE'; }); wordField.hidden = template.value !== 'KEYWORD_ALERT'; };
    template.onchange = show;
    show();
    const create = form('添加', [field('类型', template), field('群', group), ...fileFields, wordField, field('每天最多处理次数', limit)],
      () => api('/api/admin/subscriptions', 'POST', {template: template.value, groupId: Number(group.value), maxRunsPerDay: Number(limit.value),
        keyColumn: keyColumn.value, draft: draft.input.checked, keywords: keywords.value}), '已添加，启用后开始工作');
    const describe = i => i.template === 'KEYWORD_ALERT' ? i.params.keywords.join('、')
      : '编号列：' + (i.params.keyColumn || '自动识别') + (i.params.draft ? '；生成待审核回复' : '');
    const base = '/api/admin/subscriptions/';
    const unseen = runs.filter(r => !r.seen).length;
    return [
      panel('提醒记录' + (unseen ? '（' + unseen + ' 条未读）' : ''), '显示最近 100 条，只在后台可见。', unseen ? button('全部标为已读',
        e => run(() => api('/api/admin/subscription-runs/seen', 'POST', {}), '', e.target)) : null,
        runs.length ? runs.map(r => h('div', {class: 'item'}, h('div', {class: 'item-head'}, h('div', {class: 'meta'}, names[r.template] + ' · ' + r.groupName + ' · ' + time(r.createdAt)),
          h('div', {}, r.seen ? null : tag('未读', 'warn'), tag(...states[r.status]))), h('p', {class: 'body-text'}, r.output),
          r.outboxId ? h('div', {class: 'meta'}, '已在“审核发送”生成待审核回复 #' + r.outboxId) : null,
          r.status === 'FAILED' ? h('div', {class: 'actions'}, button('重试', e => run(() => api('/api/admin/subscription-runs/' + r.id + '/retry', 'POST', {}), '稍后重新处理', e.target))) : null))
          : h('p', {class: 'empty'}, '还没有记录。')),
      panel('自动提醒', '只处理启用之后收到的内容。', table(['类型', '群', '条件', '每天上限', '状态', ''], items.map(i => [names[i.template], i.groupName, describe(i), i.maxRunsPerDay,
        tag(i.enabled ? '已启用' : '已停用', i.enabled ? 'ok' : 'warn'), h('div', {class: 'actions'},
          button(i.enabled ? '停用' : '启用', e => run(() => api(base + i.id + '/enabled', 'PUT', {enabled: !i.enabled}), '已保存', e.target)),
          button('删除', e => { if (confirm('同时删除它的提醒记录。确定？')) run(() => api(base + i.id, 'DELETE'), '已删除', e.target); }, 'danger'))]), '还没有自动提醒。')),
      panel('添加自动提醒', null, groups.length ? create : h('p', {class: 'empty'}, '请先登记群。'))
    ];
  }
});
