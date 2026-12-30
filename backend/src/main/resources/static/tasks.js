'use strict';
(() => {
  const {h, api, run, field, select, panel, tag, button} = Admin;
  const states = {TODO: '待办', DOING: '进行中', DONE: '已完成', CANCELLED: '已取消'};
  const clock = ms => ms === null ? '' : new Date(ms).toISOString().slice(11, 19) + ' ';

  function card(t) {
    const candidate = t.status === 'CANDIDATE';
    const due = h('input', {type: 'date', value: t.dueOn || ''});
    const note = h('textarea', {rows: 2, maxLength: 2000, value: t.note || ''});
    const status = select(Object.entries(states).map(([value, label]) => ({value, label})), candidate ? 'TODO' : t.status);
    const path = '/api/me/tasks/' + t.id;
    const body = () => ({revision: t.revision, dueOn: due.value || null, note: note.value});
    return h('article', {class: 'item task-item'}, h('div', {class: 'item-head'}, h('h3', {}, t.title),
      h('div', {class: 'actions'}, t.dueOn ? h('span', {class: 'meta'}, '截止 ' + t.dueOn) : null,
        t.overdue ? tag('已逾期', 'bad') : t.dueToday ? tag('今天到期', 'warn') : null,
        tag(candidate ? '待确认' : states[t.status], t.status === 'DONE' ? 'ok' : ''))),
      t.detail ? h('p', {class: 'body-text'}, t.detail) : null,
      h('div', {class: 'meta'}, [t.projectName, t.meetingTitle && '会议：' + t.meetingTitle, t.dueText && '原话日期：' + t.dueText].filter(Boolean).join(' · ')),
      t.evidence.length ? h('details', {}, h('summary', {}, '会议原话'), t.evidence.map(l => h('div', {class: 'meta'},
        clock(l.startMs) + (l.speaker || '未知发言人') + '：' + l.body))) : null,
      t.note && !candidate ? h('p', {class: 'body-text task-note'}, '进展：' + t.note) : null,
      h('details', {class: 'task-editor', open: candidate}, h('summary', {}, candidate ? '确认负责人' : '更新进展与状态'),
      h('div', {class: 'form'}, field('截止日期', due), candidate ? null : field('状态', status), field(candidate ? '说明或拒绝原因' : '进展', note, null, true)),
      h('div', {class: 'actions'}, candidate ? [button('确认由我负责', e => run(() => api(path + '/confirm', 'POST', body()), '已确认', e.target), 'primary'),
        button('不是我的', e => run(() => api(path + '/reject', 'POST', body()), '已退回', e.target))]
        : button('保存', e => run(() => api(path, 'PATCH', {...body(), status: status.value}), '已保存', e.target), 'primary'))));
  }

  const list = (title, tasks, empty) => tasks.length || empty
    ? panel(title + '（' + tasks.length + '）', null, tasks.length ? tasks.map(card) : h('p', {class: 'empty'}, empty)) : null;

  Admin.addTab({id: 'open', title: '当前', async render() {
    const tasks = await api('/api/me/tasks');
    const open = tasks.filter(t => ['TODO', 'DOING'].includes(t.status));
    const urgent = open.filter(t => t.overdue || t.dueToday);
    return [list('需要确认', tasks.filter(t => t.status === 'CANDIDATE')), list('今天到期和已逾期', urgent),
      list('其他待办', open.filter(t => !urgent.includes(t)), '没有其他待办。')].filter(Boolean);
  }});
  Admin.addTab({id: 'closed', title: '已结束', async render() {
    const tasks = await api('/api/me/tasks');
    return list('已结束', tasks.filter(t => ['DONE', 'CANCELLED'].includes(t.status)), '还没有已结束的待办。');
  }});

  Auth.ready().then(me => {
    document.getElementById('who').textContent = me.displayName || me.username;
    document.getElementById('adminLink').hidden = me.role !== 'ADMIN';
    Admin.start();
  });
})();
