'use strict';
Admin.addTab({
  id: 'collector', title: '采集状态',
  async render() {
    const {h, api, run, field, checkbox, form, panel, table, time, tag, button} = Admin;
    const [status, collectors, quarantine] = await Promise.all([api('/api/collector/status'),
      api('/api/admin/collectors'), api('/api/admin/quarantine')]);
    const states = {CONNECTED: '已连接', CONNECTING: '连接中', POLLING: '轮询中', RECONNECT_WAIT: '等待重连',
      WAITING_CONFIG: '等待后台配置', BLOCKED: '后台拒绝，已暂停', DISABLED: '未启用，由 Windows 采集端推送',
      NOT_CONFIGURED: '未配置账号或令牌', STOPPED: '已停止'};
    const reasons = {POSITION_CONFLICT: '同一位置内容不同', PARSE_FAILED: '无法解析', STORE_FAILED: '无法入库'};
    const act = (row, path, message) => e => run(
      () => api('/api/admin/quarantine/' + row.id + '/' + path, 'POST', {}), message, e.target);
    const showCode = result => '绑定码：' + result.code.match(/.{4}/g).join('-')
      + '。请在 30 分钟内填到 Windows 采集端，只能使用一次，离开本页后不再显示。';

    const items = collectors.map(c => {
      const beat = c.heartbeat || {};
      const stream = beat.messages || {};
      const events = beat.events || {};
      const save = (enabled, canSend, message) => e => run(
        () => api('/api/admin/collectors/' + c.id, 'PUT', {enabled, canSend}), message, e.target);
      const problems = [stream.error, events.error && '作者更新：' + events.error,
        beat.send_error && '发送：' + beat.send_error, beat.media_error && '附件：' + beat.media_error].filter(Boolean);
      return h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          h('div', {}, h('h3', {}, c.name), h('div', {class: 'meta'}, '账号 ' + c.accountId + ' · 来源实例 ' + c.sourceInstance)),
          !c.enabled ? tag('已停用', 'warn') : !c.bound ? tag('等待绑定', 'warn') : c.online ? tag('在线', 'ok') : tag('离线', 'bad')),
        c.lastSeenAt ? h('div', {class: 'meta'}, '最近心跳 ' + time(c.lastSeenAt) + ' · 版本 ' + (beat.version || '-')
          + ' · 收消息：' + (states[stream.state] || '未知') + '，已处理到 ' + (stream.position ?? '-')
          + ' · 作者更新：' + (states[events.state] || '未知')
          + ' · 发送：' + (beat.send_enabled ? '已开启' : '未开启')) : null,
        problems.length ? h('div', {class: 'meta'}, problems.join('；')) : null,
        h('div', {class: 'actions'},
          button(c.bound ? '重新绑定' : '生成绑定码', e => {
            if (c.bound && !confirm('新电脑绑定成功后，现在使用的采集端会立即失效。继续？')) return;
            run(() => api('/api/admin/collectors/' + c.id + '/code', 'POST', {}), showCode, e.target);
          }),
          button(c.canSend ? '取消发送权限' : '允许发送', e => {
            if (!c.canSend && !confirm('允许后，这台电脑会把审核通过的消息发到微信群。确定？')) return;
            save(c.enabled, !c.canSend, '已保存')(e);
          }),
          button(c.enabled ? '停用' : '启用', save(!c.enabled, c.canSend, c.enabled ? '已停用' : '已启用'))));
    });

    const name = h('input', {required: true, maxLength: 128, placeholder: '例如：办公室云桌面'});
    const account = h('input', {required: true, maxLength: 128, value: collectors[0]?.accountId || ''});
    const instance = h('input', {maxLength: 64, placeholder: 'default'});
    const send = checkbox('允许发送审核通过的消息', false);
    const create = form('登记采集端', [field('名称', name), field('WeRC 账号 ID', account),
      field('来源实例', instance, '同一账号更换电脑或重装桌面端时，填写一个新名称，例如 pc2。'), send.node],
      () => api('/api/admin/collectors', 'POST', {name: name.value, accountId: account.value,
        sourceInstance: instance.value, canSend: send.input.checked}), showCode);

    return [
      panel('Windows 采集端', '安装在登录微信的电脑上，只上传已登记群的消息。超过 90 秒没有心跳显示离线。',
        items.length ? items : h('p', {class: 'empty'}, '还没有登记采集端。')),
      panel('登记采集端', null, create),
      panel('本机直连', '后台和微信在同一台电脑时使用。', table(['状态', '账号', '已处理位置', '最近事件', '最近错误'],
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
