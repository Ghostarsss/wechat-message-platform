'use strict';
Admin.addTab({
  id: 'reports', title: '日报周报',
  async render() {
    const {h, api, run, refresh, field, select, checkbox, checklist, form, panel, time, tag, button} = Admin;
    const [data, groups] = await Promise.all([api('/api/admin/reports'), api('/api/admin/groups')]);
    const schedule = data.schedule;
    const type = {daily: '日报', weekly: '周报'};

    const daily = checkbox('每天生成日报', schedule.dailyEnabled);
    const weekly = checkbox('每周生成周报', schedule.weeklyEnabled);
    const dailyTime = h('input', {type: 'time', required: true, value: schedule.dailyTime});
    const weeklyTime = h('input', {type: 'time', required: true, value: schedule.weeklyTime});
    const weeklyDay = select(['一', '二', '三', '四', '五', '六', '日'].map((d, i) => ({value: i + 1, label: '星期' + d})), schedule.weeklyDay);
    const zone = h('input', {required: true, maxLength: 64, value: schedule.timeZone});
    const picked = checklist(groups.map(g => ({value: g.id, label: g.displayName})), schedule.groupIds);
    const settings = form('保存设置', [
      h('div', {class: 'wide checks'}, daily.node, weekly.node),
      field('日报时间', dailyTime, '统计到这个时间为止的 24 小时。'), field('时区', zone, '例如 Asia/Shanghai、Asia/Ho_Chi_Minh。'),
      field('周报日期', weeklyDay), field('周报时间', weeklyTime, '统计到这个时间为止的 7 天。'),
      h('div', {class: 'wide'}, h('p', {class: 'hint'}, '生成报告的群，不选表示全部已登记且采集中的群'), picked.node)
    ], () => api('/api/admin/reports', 'PUT', {
      dailyEnabled: daily.input.checked, weeklyEnabled: weekly.input.checked, dailyTime: dailyTime.value,
      weeklyTime: weeklyTime.value, weeklyDay: Number(weeklyDay.value), timeZone: zone.value.trim(), groupIds: picked.ids()
    }), '报告设置已保存');

    const start = name => {
      const busy = data.running.includes(name);
      const control = button(busy ? type[name] + '生成中…' : '立即生成' + type[name], e =>
        run(() => api('/api/admin/reports/run', 'POST', {type: name}), '已开始生成，完成后点击“刷新”查看', e.target));
      control.disabled = busy;
      return control;
    };
    const status = {generated: ['已生成', 'ok'], no_messages: ['没有消息', ''], failed: ['生成失败', 'bad']};
    const items = data.reports.map(r => {
      const [label, kind] = status[r.status] || [r.status, ''];
      return h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          h('div', {}, h('h3', {}, r.groupName + ' · ' + (type[r.reportType] || r.reportType)),
            h('div', {class: 'meta'}, time(r.periodStart) + ' 至 ' + time(r.periodEnd))),
          tag(label, kind)),
        r.errorMessage ? h('div', {class: 'meta'}, r.errorMessage) : null,
        r.body ? h('details', {}, h('summary', {}, '查看内容'), h('p', {class: 'body-text'}, r.body)) : null);
    });
    return [
      panel('报告', '由 AI 根据群聊记录生成，只在后台查看，不会发送到群。',
        h('div', {class: 'actions', style: 'margin-bottom:12px'}, start('daily'), start('weekly'), button('刷新', refresh)),
        items.length ? items : h('p', {class: 'empty'}, '还没有报告。')),
      panel('定时设置', '需要先在“AI 助手”填写 AI Key。', settings)
    ];
  }
});
