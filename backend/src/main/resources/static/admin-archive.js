'use strict';
Admin.addTab({
  id: 'archive', title: '归档清理',
  async render() {
    const {h, api, run, notice, panel, table, button} = Admin;
    const [groups, files] = await Promise.all([api('/api/admin/groups'), api('/api/admin/archive')]);
    const size = bytes => bytes < 1048576 ? Math.ceil(bytes / 1024) + ' KB' : (bytes / 1048576).toFixed(1) + ' MB';

    const saveRetention = (group, input) => e => {
      const days = input.value.trim() ? Number(input.value) : null;
      const shorter = days && (!group.retentionDays || days < group.retentionDays);
      if (shorter && !confirm('“' + group.displayName + '”超过 ' + days + ' 天的消息和附件会在一小时内自动删除，不能恢复。确定保存？')) return;
      run(() => api('/api/admin/groups/' + group.id + '/retention', 'PUT', {retentionDays: days}), '保留期已保存', e.target);
    };
    const purge = group => async e => {
      const control = e.target;
      control.disabled = true;
      let plan;
      try {
        plan = await api('/api/admin/groups/' + group.id + '/purge-plan');
      } catch (error) {
        notice(error.message, true);
        return;
      } finally {
        control.disabled = false;
      }
      if (!plan.messageCount) { notice('这个群没有可清理的消息'); return; }
      const typed = prompt('将永久删除“' + plan.displayName + '”的 ' + plan.messageCount + ' 条消息和 '
        + plan.attachmentCount + ' 个附件（' + size(plan.storedBytes) + '），不能恢复。\n输入群名称确认：');
      if (typed === null) return;
      if (typed.trim() !== plan.displayName) { notice('群名称不一致，没有清理', true); return; }
      run(() => api('/api/admin/groups/' + group.id + '/purge', 'POST',
        {throughId: plan.throughId, planToken: plan.planToken}),
        result => '已删除 ' + result.messageCount + ' 条消息，附件文件稍后从磁盘删除', control);
    };

    const rows = groups.map(g => {
      const input = h('input', {type: 'number', min: 1, max: 3650, value: g.retentionDays || '',
        placeholder: '永久', 'aria-label': g.displayName + '保留天数'});
      return [g.displayName, h('div', {class: 'field'}, input),
        h('div', {class: 'actions'}, button('保存保留期', saveRetention(g, input)), button('清理归档', purge(g), 'danger'))];
    });
    const clearAll = e => {
      const typed = prompt('将清空全部已采集消息（所有群、所有账号）：消息、附件、待回复任务、'
        + '隔离记录和群文件资料都会从页面和检索中消失，引用原文的依据摘录会被抹掉。\n'
        + '这是软删除：数据行和附件文件还留在服务器上，但页面上没有恢复按钮，'
        + '恢复只能由管理员直接操作数据库。日报和已发送的消息保留，之后的新消息照常采集。\n'
        + '输入“清空”确认：');
      if (typed === null) return;
      if (typed.trim() !== '清空') { notice('输入不一致，没有清空', true); return; }
      run(() => api('/api/admin/messages/clear', 'POST', {}),
        result => '已清空 ' + result.messages + ' 条消息、' + result.attachments + ' 个附件、'
          + result.aiReplyJobs + ' 个待回复任务、' + result.outbox + ' 条待发回复、'
          + result.quarantine + ' 条隔离记录、' + result.knowledgeVersions + ' 个群文件版本',
        e.target);
    };

    return [
      panel('清空全部消息', '软删除全部已采集消息及关联记录，页面和检索中不再显示；'
        + '数据行和附件文件保留在服务器上，恢复只能直接操作数据库。',
        h('div', {class: 'actions'}, button('清空全部消息', clearAll, 'danger'))),
      panel('保留期与清理', '保留天数留空表示永久保留。清理归档会删除这个群现有的全部消息和附件，之后的新消息继续采集。',
        table(['群', '保留天数', ''], rows, '请先在“群与项目”登记群聊。')),
      panel('附件文件', files.pending ? '还有 ' + files.pending + ' 个文件等待删除'
        + (files.failed ? '，其中 ' + files.failed + ' 个曾删除失败，会自动重试' : '') + '。' : '没有等待删除的文件。')
    ];
  }
});
