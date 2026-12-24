'use strict';
Admin.addTab({
  id: 'wiki', title: '项目结论',
  async render() {
    const {h, api, run, field, select, form, panel, time, tag, button, refresh} = Admin;
    const topics = {OVERVIEW: '概览', MILESTONE: '里程碑', DECISION: '决定', QUESTION: '待确认问题', DELIVERABLE: '交付物'};
    const states = {CANDIDATE: ['候选', 'warn'], NEEDS_REVIEW: ['需要复核', 'bad'], CONFIRMED: ['已确认', 'ok'],
      SUPERSEDED: ['已替代', ''], REVOKED: ['已撤销', '']};
    const projects = await api('/api/admin/projects');
    if (!projects.length) return panel('项目结论', null, h('p', {class: 'empty'}, '请先在“群与项目”新建项目，并关联群。'));
    const saved = Number(sessionStorage.getItem('wikiProject'));
    const current = projects.some(p => p.id === saved) ? saved : projects[0].id;
    const project = select(projects.map(p => ({value: p.id, label: p.name})), current, {onchange: () => {
      sessionStorage.setItem('wikiProject', project.value);
      refresh();
    }});
    const {claims, task} = await api('/api/admin/projects/' + current + '/claims');
    const confirmed = claims.filter(c => c.status === 'CONFIRMED');

    const card = claim => {
      const open = ['CANDIDATE', 'NEEDS_REVIEW'].includes(claim.status);
      const fact = h('textarea', {rows: 2, maxLength: 2000, value: claim.fact});
      const from = h('input', {type: 'datetime-local'});
      const until = h('input', {type: 'datetime-local'});
      const old = select([{value: '', label: '不替代其他结论'}, ...confirmed.map(c => ({value: c.id, label: c.fact.slice(0, 60)}))],
        confirmed.some(c => c.id === claim.supersedesId) ? claim.supersedesId : '');
      const [label, kind] = states[claim.status];
      return h('div', {class: 'item'}, h('div', {class: 'item-head'}, h('div', {class: 'meta'}, topics[claim.topic] + ' · '
        + (claim.confirmedBy ? claim.confirmedBy + ' 确认于 ' + time(claim.confirmedAt) : claim.createdBy + ' 整理于 ' + time(claim.createdAt))
        + (claim.revision > 1 ? ' · 第 ' + claim.revision + ' 次修订' : '') + (claim.validUntil ? ' · 失效 ' + time(claim.validUntil) : '')),
        tag(label, kind)),
        open ? h('div', {class: 'form'}, field('结论', fact, null, true), field('生效时间', from, '留空表示现在'),
          field('失效时间', until, '留空表示长期有效'), field('替代已有结论', old, '只有在这里明确选择，旧结论才会失效。', true))
          : h('p', {class: 'body-text'}, claim.fact),
        claim.evidence.length ? h('details', {open}, h('summary', {}, '原文（' + claim.evidence.length + ' 条）'),
          claim.evidence.map(e => h('div', {class: 'item'}, h('div', {class: 'meta'}, e.title), h('div', {class: 'body-text'}, e.excerpt))))
          : h('p', {class: 'hint'}, '管理员填写，没有原文，只在后台使用。'),
        h('div', {class: 'actions'}, open ? button('确认', e => run(() => api('/api/admin/claims/' + claim.id + '/confirm', 'POST',
          {fact: fact.value, validFrom: from.value || null, validUntil: until.value || null, supersedesId: old.value ? Number(old.value) : null}),
          '已确认', e.target), 'primary') : null,
          open || claim.status === 'CONFIRMED' ? button(open ? '不采用' : '撤销', e => {
            if (open || confirm('撤销后，检索和新的回复不再使用这条结论。确定？')) run(() => api('/api/admin/claims/' + claim.id + '/revoke', 'POST', {}), '已处理', e.target);
          }) : null));
    };

    const day = offset => { const d = new Date(Date.now() + offset * 86400000); return new Date(d - d.getTimezoneOffset() * 60000).toISOString().slice(0, 10); };
    const begin = h('input', {type: 'date', required: true, value: day(-30)});
    const end = h('input', {type: 'date', required: true, value: day(0)});
    const extract = form('开始整理', [field('从', begin), field('到', end)], () => api('/api/admin/projects/' + current + '/claims/extract', 'POST',
      {from: begin.value + 'T00:00:00', until: end.value + 'T23:59:59'}), '已开始整理，稍后刷新查看');
    const topic = select(Object.entries(topics).map(([value, label]) => ({value, label})), 'DECISION');
    const text = h('textarea', {rows: 2, required: true, maxLength: 2000});
    const create = form('添加为候选', [field('分类', topic), field('内容', text, null, true)],
      () => api('/api/admin/projects/' + current + '/claims', 'POST', {topic: topic.value, fact: text.value}), '已添加，确认后生效');
    const pending = claims.filter(c => ['CANDIDATE', 'NEEDS_REVIEW'].includes(c.status));
    const past = claims.filter(c => ['SUPERSEDED', 'REVOKED'].includes(c.status));
    return [
      panel('项目', null, field('选择项目', project)),
      panel('待处理', 'AI 只整理候选，确认后才会作为当前结论使用。', pending.length ? pending.map(card) : h('p', {class: 'empty'}, '没有待处理的内容。')),
      panel('当前结论', null, confirmed.length ? Object.keys(topics).map(key => confirmed.filter(c => c.topic === key).map(card))
        : h('p', {class: 'empty'}, '还没有已确认的结论。')),
      panel('从群聊整理', '使用所选时间内属于这个项目的文字消息，会调用 AI。群关联了多个项目时，只使用已归类到本项目的消息。', extract,
        task ? h('p', {class: 'hint'}, time(task.at) + ' ' + task.message, ' ', button('刷新', () => refresh())) : null),
      panel('手工添加', null, create),
      past.length ? h('details', {class: 'panel'}, h('summary', {}, '历史结论（' + past.length + '）'), past.map(card)) : null
    ].filter(Boolean);
  }
});
