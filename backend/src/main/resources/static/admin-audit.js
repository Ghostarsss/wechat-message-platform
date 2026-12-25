'use strict';
Admin.addTab({
  id: 'audit', title: '操作记录',
  async render() {
    const {h, api, panel, table, time} = Admin;
    const names = {
      group_registered: '登记群聊', group_collection_changed: '修改采集开关',
      outbox_approved: '批准发送', outbox_rejected: '驳回发送', outbox_retried: '重试发送',
      ai_settings_updated: '修改 AI 设置', ai_reply_generated: '生成 AI 回复', ai_reply_failed: 'AI 回复失败',
      report_schedule_updated: '修改报告设置', report_generated: '生成报告',
      group_retention_changed: '修改保留期', group_archive_purged: '清理归档', retention_expired: '删除过期消息'
    };
    const rows = await api('/api/admin/audit');
    return panel('操作记录', '最近 100 条管理操作和后台任务记录。',
      table(['时间', '操作', '操作人', '详情'], rows.map(r => [
        time(r.createdAt), names[r.eventType] || r.eventType, r.actor,
        h('span', {class: 'meta'}, JSON.stringify(r.details))]), '还没有记录。'));
  }
});
