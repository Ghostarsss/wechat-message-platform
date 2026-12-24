'use strict';
Admin.addTab({
  id: 'collector', title: '采集状态',
  async render() {
    const {h, api, run, panel, table, time, button} = Admin;
    const [status, quarantine] = await Promise.all([api('/api/collector/status'), api('/api/admin/quarantine')]);
    const states = {CONNECTED: '已连接', CONNECTING: '连接中', POLLING: '轮询中', RECONNECT_WAIT: '等待重连',
      DISABLED: '未启用，由 Windows 采集端推送', NOT_CONFIGURED: '未配置账号或令牌', STOPPED: '已停止'};
    const reasons = {POSITION_CONFLICT: '同一位置内容不同', PARSE_FAILED: '无法解析', STORE_FAILED: '无法入库'};
    const act = (row, path, message) => e => run(
      () => api('/api/admin/quarantine/' + row.id + '/' + path, 'POST', {}), message, e.target);
    return [
      panel('本机直连', null, table(['状态', '账号', '已处理位置', '最近事件', '最近错误'],
        [[states[status.state] || status.state, status.accountId || '-', String(status.persistedPosition),
          status.lastEventAt ? new Date(status.lastEventAt).toLocaleString('zh-CN') : '-', status.lastError || '-']])),
      panel('隔离的消息', '不能安全保存的消息会放在这里，不影响其他消息。重新处理只会存档，不会触发回复。',
        table(['群', '位置', '原因', '说明', '时间', ''], quarantine.map(row => [
          row.groupName || '未登记或无法确认', String(row.position), reasons[row.reason] || row.reason,
          row.detail || '', time(row.createdAt), h('div', {class: 'actions'},
            row.repairable ? button('重新处理', act(row, 'repair', '已重新入库')) : null,
            button('忽略', act(row, 'ignore', '已忽略')))]), '没有隔离的消息。'))
    ];
  }
});
