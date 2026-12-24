'use strict';
(() => {
  const {h, api, run, notice, field, select, form, panel, table, time, tag, button, refresh} = Admin;
  const states = {CANDIDATE: ['待确认', 'warn'], TODO: ['待办', ''], DOING: ['进行中', 'ok'], DONE: ['已完成', 'ok'],
    CANCELLED: ['已取消', ''], REJECTED: ['不采用', '']};
  const clock = ms => ms === null || ms === undefined ? '' : new Date(ms).toISOString().slice(11, 19);
  const spoken = l => h('div', {class: 'meta'}, '［' + (l.seq || '') + '］' + clock(l.startMs) + ' ' + (l.speaker || '未知发言人') + '：' + (l.body || l.text));

  async function send(file, preview, info) {
    const data = new FormData();
    data.append('file', file);
    data.append('preview', preview);
    data.append('info', JSON.stringify(info || {}));
    const response = await Auth.fetch('/api/admin/meetings/import', {method: 'POST', body: data});
    const result = await response.json().catch(() => null);
    if (!response.ok) throw new Error(result?.message || '导入失败（HTTP ' + response.status + '）');
    return result;
  }

  Admin.addTab({
    id: 'meetings', title: '会议',
    async render() {
      const [meetings, projects] = await Promise.all([api('/api/admin/meetings'), api('/api/admin/projects')]);
      const file = h('input', {type: 'file', accept: '.srt,.vtt,.txt', required: true});
      const title = h('input', {required: true, maxLength: 255});
      const held = h('input', {type: 'datetime-local', required: true});
      const project = select([{value: '', label: '不指定'}, ...projects.map(p => ({value: p.id, label: p.name}))]);
      const preview = h('div', {});
      file.onchange = async () => {
        preview.replaceChildren();
        if (!file.files[0]) return;
        try {
          const d = await send(file.files[0], true);
          preview.replaceChildren(h('p', {class: 'hint'}, '识别到 ' + d.total + ' 句，其中 ' + d.withoutSpeaker + ' 句没有发言人，'
            + d.withoutTime + ' 句没有时间。下面是前 ' + d.lines.length + ' 句，请核对后再导入。'),
            table(['时间', '发言人', '原话'], d.lines.map(l => [clock(l.startMs), l.speaker || '未知', l.text]), ''));
        } catch (error) { notice(error.message, true); }
      };
      const create = form('导入', [field('逐字稿文件', file, '支持 SRT、VTT 和带时间的文本，最大 10 MB。'), field('会议名称', title),
        field('会议开始时间', held, '用于换算“周四”“明天”等说法。'), field('项目', project), h('div', {class: 'wide'}, preview)],
        () => send(file.files[0], false, {title: title.value, heldAt: held.value, projectId: project.value ? Number(project.value) : null}), '已导入');
      const card = m => {
        const body = h('div', {});
        const details = h('details', {class: 'item'}, h('summary', {}, m.title + ' · ' + time(m.heldAt) + (m.projectName ? ' · ' + m.projectName : '')
          + ' · ' + m.lineCount + ' 句 · ' + m.taskCount + ' 条待办'), m.task ? h('p', {class: 'hint'}, m.task.message) : null,
          h('div', {class: 'actions'}, button('整理纪要和待办', e => run(() => api('/api/admin/meetings/' + m.id + '/extract', 'POST', {}),
            '已开始整理，稍后刷新查看', e.target), 'primary'), button('刷新', () => refresh()), button('删除', e => {
            if (confirm('将删除逐字稿和由它产生的 ' + m.taskCount + ' 条待办，不能恢复。确定？'))
              run(() => api('/api/admin/meetings/' + m.id, 'DELETE'), '已删除', e.target);
          }, 'danger')), body);
        details.ontoggle = async () => {
          if (!details.open || body.childNodes.length) return;
          try {
            const d = await api('/api/admin/meetings/' + m.id);
            body.append(...[d.summary ? h('div', {}, h('h3', {}, '纪要草稿（AI 整理）'), h('p', {class: 'body-text'}, d.summary)) : null,
              h('h3', {}, '逐字稿'), ...d.lines.map(spoken)].filter(Boolean));
          } catch (error) { notice(error.message, true); }
        };
        return details;
      };
      return [panel('导入逐字稿', '从腾讯会议等软件导出逐字稿后在这里导入。请确认参会人已知情并允许使用。', create),
        panel('会议', null, meetings.length ? meetings.map(card) : h('p', {class: 'empty'}, '还没有导入会议。'))];
    }
  });

  Admin.addTab({
    id: 'tasks', title: '待办',
    async render() {
      const [tasks, users, projects] = await Promise.all([api('/api/admin/tasks'), api('/api/admin/users'), api('/api/admin/projects')]);
      const people = [{value: '', label: '待分配'}, ...users.filter(u => u.enabled).map(u => ({value: u.id, label: u.displayName}))];
      const card = t => {
        const title = h('input', {value: t.title, maxLength: 500});
        const detail = h('textarea', {rows: 2, maxLength: 2000, value: t.detail || ''});
        const owner = select(people, t.ownerId || '');
        const due = h('input', {type: 'date', value: t.dueOn || ''});
        const status = select(Object.entries(states).map(([value, s]) => ({value, label: s[0]})), t.status);
        const [label, kind] = states[t.status];
        const help = h('div', {});
        return h('details', {class: 'item'}, h('summary', {}, t.title + ' · ' + (t.ownerName || '待分配') + ' · ' + (t.dueOn || '未定日期') + ' ', tag(label, kind)),
          h('div', {class: 'meta'}, [t.meetingTitle && '会议：' + t.meetingTitle, t.projectName, t.ownerHint && '原话负责人：' + t.ownerHint,
            t.dueText && '原话日期：' + t.dueText, t.note && '本人说明：' + t.note].filter(Boolean).join(' · ')),
          t.evidence.map(spoken),
          h('div', {class: 'form'}, field('内容', title, null, true), field('说明', detail, null, true),
            field('负责人', owner, '更换后由新负责人确认。'), field('截止日期', due), field('状态', status)),
          h('div', {class: 'actions'}, button('保存', e => run(() => api('/api/admin/tasks/' + t.id, 'PATCH', {revision: t.revision, title: title.value,
            detail: detail.value, ownerId: owner.value ? Number(owner.value) : null, dueOn: due.value || null, status: status.value}), '已保存', e.target), 'primary'),
            button('查找资料并给建议', async e => {
              e.target.disabled = true;
              try {
                const d = await api('/api/admin/knowledge/query', 'POST', {answer: true, query: '完成这项工作需要的步骤、材料和注意事项：' + t.title});
                help.replaceChildren(h('p', {class: 'body-text'}, d.answer || '没有找到相关资料。'), h('div', {class: 'meta'},
                  (d.answer ? 'AI 建议，不是会议决定。来源：' : '') + d.items.slice(0, 10).map((i, n) => (n + 1) + '. ' + i.title).join('；')));
              } catch (error) { notice(error.message, true); }
              e.target.disabled = false;
            })), help);
      };
      const title = h('input', {required: true, maxLength: 500});
      const owner = select(people);
      const due = h('input', {type: 'date'});
      const project = select([{value: '', label: '不指定'}, ...projects.map(p => ({value: p.id, label: p.name}))]);
      const create = form('添加', [field('内容', title, null, true), field('负责人', owner), field('截止日期', due), field('项目', project)],
        () => api('/api/admin/tasks', 'POST', {title: title.value, ownerId: owner.value ? Number(owner.value) : null, dueOn: due.value || null,
          projectId: project.value ? Number(project.value) : null}), '已添加');
      const open = tasks.filter(t => ['CANDIDATE', 'TODO', 'DOING'].includes(t.status));
      const closed = tasks.filter(t => !open.includes(t));
      return [panel('进行中', '会议整理出的事项先分配负责人，再由本人在“我的待办”确认。', h('p', {}, h('a', {class: 'btn', href: 'tasks.html'}, '打开我的待办')),
        open.length ? open.map(card) : h('p', {class: 'empty'}, '没有待处理的待办。')),
        panel('添加待办', null, create),
        closed.length ? h('details', {class: 'panel'}, h('summary', {}, '已结束（' + closed.length + '）'), closed.map(card)) : null].filter(Boolean);
    }
  });
})();
