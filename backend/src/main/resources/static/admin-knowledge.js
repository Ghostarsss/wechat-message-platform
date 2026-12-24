'use strict';
(() => {
  const {h, api, run, notice, field, select, checkbox, checklist, form, panel, table, time, tag, button} = Admin;
  const categories = {POLICY: '公司制度', PROJECT: '项目资料', OTHER: '其他', GROUP_FILE: '群文件'};
  const versions = {DRAFT: ['草稿', 'warn'], PUBLISHED: ['已发布', 'ok'], SUPERSEDED: ['已替代', ''],
    WITHDRAWN: ['已撤回', ''], RECEIVED: ['群里收到', '']};
  const parsing = {PENDING: ['等待解析', 'warn'], NEEDS_OCR: ['没有文字', 'bad'], FAILED: ['解析失败', 'bad']};
  const kinds = {MESSAGE: '群聊原话', BLOCK: '资料', CLAIM: '项目结论', LINE: '会议发言', MAIL: '邮件'};
  const accept = '.xlsx,.xls,.csv,.docx,.pptx,.pdf,.md,.txt';

  async function upload(file, info, documentId) {
    const data = new FormData();
    data.append('file', file);
    if (documentId) data.append('documentId', documentId);
    else data.append('info', JSON.stringify(info));
    const response = await Auth.fetch('/api/admin/knowledge/documents', {method: 'POST', body: data});
    const result = await response.json().catch(() => null);
    if (!response.ok) throw new Error(result?.message || '上传失败（HTTP ' + response.status + '）');
  }

  function download(version) {
    return button('下载', async e => {
      e.target.disabled = true;
      try {
        const response = await Auth.fetch('/api/admin/knowledge/versions/' + version.id + '/download');
        if (!response.ok) throw new Error('文件不存在或已清理');
        const url = URL.createObjectURL(await response.blob());
        h('a', {href: url, download: version.fileName}).click();
        setTimeout(() => URL.revokeObjectURL(url), 10000);
      } catch (error) { notice(error.message, true); }
      e.target.disabled = false;
    });
  }

  function compare(document) {
    const ready = document.versions.filter(v => v.parseStatus === 'PARSED' && /\.(xlsx|xls|csv)$/i.test(v.fileName));
    if (ready.length < 2) return null;
    const options = ready.map(v => ({value: v.id, label: '第 ' + v.versionNo + ' 版 · ' + time(v.createdAt)}));
    const before = select(options, ready[1].id);
    const after = select(options, ready[0].id);
    const key = h('input', {placeholder: '自动识别'});
    const result = h('div', {});
    const types = {ADDED: '新增', REMOVED: '移除', CHANGED: '修改', FORMULA: '公式变化'};
    const cell = c => c ? (c.address + '：' + (c.value || '空') + (c.formula ? '（公式 ' + c.formula + '）' : '')) : '';
    return h('details', {}, h('summary', {}, '比较两个版本'), h('div', {class: 'form'}, field('旧版', before),
      field('新版', after), field('业务编号列', key), h('div', {class: 'actions wide'}, button('比较', async () => {
        try {
          const d = await api('/api/admin/knowledge/compare?before=' + before.value + '&after=' + after.value
            + '&keyColumn=' + encodeURIComponent(key.value.trim()));
          result.replaceChildren(h('p', {class: 'hint'}, '按“' + d.keyColumn + '”比较，共 ' + d.total + ' 处变化'
            + (d.total > d.changes.length ? '，只显示前 ' + d.changes.length + ' 处' : '') + '。'
            + (d.addedColumns.length ? '新增列：' + d.addedColumns.join('、') + '。' : '')
            + (d.removedColumns.length ? '移除列：' + d.removedColumns.join('、') + '。' : '') + d.problems.join('；')),
            table(['编号', '变化', '列', '旧版', '新版'], d.changes.map(c => [c.key, types[c.type], c.column, cell(c.before), cell(c.after)]), '没有变化。'));
        } catch (error) { notice(error.message, true); }
      }, 'primary'))), result);
  }

  function item(document, groups) {
    const base = '/api/admin/knowledge/';
    const own = document.category !== 'GROUP_FILE';
    const parts = document.versions.map(v => {
      const [label, kind] = versions[v.status];
      const state = parsing[v.parseStatus];
      const from = h('input', {type: 'datetime-local'});
      const until = h('input', {type: 'datetime-local'});
      return h('div', {class: 'item'}, h('div', {class: 'item-head'}, h('div', {class: 'meta'},
        '第 ' + v.versionNo + ' 版 · ' + v.fileName + ' · ' + time(v.createdAt) + ' · ' + v.blockCount + ' 段'
        + (v.validFrom ? ' · 生效 ' + time(v.validFrom) : '') + (v.validUntil ? ' · 失效 ' + time(v.validUntil) : '')),
        h('div', {}, tag(label, kind), state ? tag(state[0], state[1]) : null)),
        v.parseError ? h('div', {class: 'meta'}, v.parseError) : null,
        h('div', {class: 'actions'}, download(v),
          v.status === 'DRAFT' && v.parseStatus === 'PARSED' ? h('details', {}, h('summary', {}, '发布'),
            field('生效时间', from, '留空表示立即生效'), field('失效时间', until, '留空表示长期有效'),
            button('确认发布', e => run(() => api(base + 'versions/' + v.id + '/publish', 'POST',
              {validFrom: from.value || null, validUntil: until.value || null}), '已发布', e.target), 'primary')) : null,
          own && ['DRAFT', 'PUBLISHED'].includes(v.status) ? button('撤回', e => {
            if (confirm('撤回后，检索和新的回复不再使用这一版。确定？')) run(() => api(base + 'versions/' + v.id + '/withdraw', 'POST', {}), '已撤回', e.target);
          }) : null,
          v.parseStatus === 'FAILED' ? button('重新解析', e => run(() => api(base + 'versions/' + v.id + '/parse', 'POST', {}), '已重新排队', e.target)) : null));
    });
    const file = h('input', {type: 'file', accept, hidden: true, onchange: () => {
      if (file.files[0]) run(() => upload(file.files[0], null, document.id), '已上传新版本，解析后可以发布');
    }});
    const audience = checklist(groups.map(g => ({value: g.id, label: g.displayName})), document.groupIds);
    return h('details', {class: 'item'}, h('summary', {}, document.title + ' · ' + categories[document.category]
      + (document.projectName ? ' · ' + document.projectName : '') + (document.groupName ? ' · ' + document.groupName : '')
      + (own ? document.groupIds.length ? ' · 可用于 ' + document.groupIds.length + ' 个群的回复' : ' · 仅后台查看' : '')),
      own ? h('div', {class: 'actions'}, file, button('上传新版本', () => file.click())) : null,
      own ? h('details', {}, h('summary', {}, '可用于哪些群的回复'), h('p', {class: 'hint'}, '勾选后，机器人可以在这些群里引用已发布的内容。'),
        audience.node, button('保存', e => run(() => api(base + 'documents/' + document.id + '/audience', 'PUT',
          {groupIds: audience.ids()}), '已保存', e.target))) : null,
      compare(document), parts);
  }

  Admin.addTab({
    id: 'knowledge', title: '资料',
    async render() {
      const [data, groups, projects] = await Promise.all([api('/api/admin/knowledge/documents'), api('/api/admin/groups'),
        api('/api/admin/projects')]);
      const title = h('input', {required: true, maxLength: 255});
      const category = select(['POLICY', 'PROJECT', 'OTHER'].map(value => ({value, label: categories[value]})));
      const project = select([{value: '', label: '不指定'}, ...projects.map(p => ({value: p.id, label: p.name}))]);
      const file = h('input', {type: 'file', accept, required: true});
      const create = form('上传', [field('资料名称', title), field('类别', category), field('项目', project),
        field('文件', file, '支持 Excel、CSV、Word、PPT、PDF、Markdown 和文本，最大 32 MB。扫描件暂时读不出文字。')],
        () => upload(file.files[0], {title: title.value, category: category.value, projectId: project.value ? Number(project.value) : null}),
        '已上传，解析后可以发布');
      const own = data.documents.filter(d => d.category !== 'GROUP_FILE');
      const received = data.documents.filter(d => d.category === 'GROUP_FILE');
      return [panel('上传资料', '上传后是草稿，发布后才会被检索和引用。', create),
        panel('公司与项目资料', null, own.length ? own.map(d => item(d, groups)) : h('p', {class: 'empty'}, '还没有上传资料。')),
        panel('群里收到的文件', '同一个群里同名的文件按版本排列，只用于这个群。', received.length ? received.map(d => item(d, groups))
          : h('p', {class: 'empty'}, '还没有收到可以解析的文件。')),
        panel('检索状态', '已收录 ' + data.index.documents + ' 条，等待更新 ' + data.index.pending + ' 条。',
          button('重建检索', e => { if (confirm('重建期间检索结果不完整，不影响收消息。确定？')) run(() => api('/api/admin/knowledge/rebuild', 'POST', {}), '正在重建', e.target); }))];
    }
  });

  Admin.addTab({
    id: 'search', title: '查找与提问',
    async render() {
      const groups = await api('/api/admin/groups');
      const query = h('input', {required: true, maxLength: 1000, placeholder: '例如：D12 现在的交付日期'});
      const group = select([{value: '', label: '全部内容'}, ...groups.map(g => ({value: g.id, label: '只看 ' + g.displayName + ' 可用的内容'}))]);
      const from = h('input', {type: 'date'});
      const until = h('input', {type: 'date'});
      const answer = checkbox('让 AI 根据找到的内容回答', false);
      const output = h('div', {});
      const submit = h('button', {class: 'btn primary', type: 'submit'}, '查找');
      const deep = button('深入查找', async () => {
        if (!query.reportValidity()) return;
        deep.disabled = true;
        notice('正在逐步查找，最长 60 秒…');
        try {
          const data = await api('/api/admin/knowledge/deep', 'POST', {query: query.value});
          notice('');
          output.replaceChildren(...[h('div', {class: 'item'}, h('h3', {}, 'AI 回答'), h('p', {class: 'body-text'}, data.answer || data.note),
            h('details', {}, h('summary', {}, '查找过程（' + data.steps.length + ' 步）'),
              data.steps.map(s => h('div', {class: 'meta'}, ({search: '查找', context: '查看上下文', compare: '比较版本'}[s.action] || s.action) + ' ' + s.input + '：' + s.outcome)))),
            ...data.items.map(card)]);
        } catch (error) { notice(error.message, true); }
        deep.disabled = false;
      });
      const card = (e, i) => {
        const more = h('div', {});
        return h('div', {class: 'item'}, h('div', {class: 'meta'}, (i + 1) + '. ' + kinds[e.kind] + ' · ' + e.title + ' · ' + time(e.at)),
          h('div', {class: 'body-text'}, e.text), h('div', {class: 'actions'}, button('查看上下文', async () => {
            try {
              const rows = await api('/api/admin/knowledge/evidence/' + e.kind + '/' + e.id);
              more.replaceChildren(...rows.map(r => h('div', {class: 'meta'}, (r.id === e.id ? '▶ ' : '') + time(r.at) + ' ' + r.title + '：' + r.text)));
            } catch (error) { notice(error.message, true); }
          })), more);
      };
      const node = h('form', {class: 'form', onsubmit: async event => {
        event.preventDefault();
        submit.disabled = true;
        notice('');
        try {
          const data = await api('/api/admin/knowledge/query', 'POST', {query: query.value, groupId: group.value ? Number(group.value) : null,
            from: from.value ? from.value + 'T00:00:00' : null, until: until.value ? until.value + 'T23:59:59' : null, answer: answer.input.checked});
          output.replaceChildren(...[data.answer ? h('div', {class: 'item'}, h('h3', {}, 'AI 回答'), h('p', {class: 'body-text'}, data.answer),
            h('div', {class: 'meta'}, '编号对应下面的内容。这里的回答不会发到群里。')) : null,
            ...data.items.map(card), data.items.length ? null : h('p', {class: 'empty'}, '没有找到相关内容。')].filter(Boolean));
        } catch (error) { notice(error.message, true); }
        submit.disabled = false;
      }}, field('要找什么', query, null, true), field('范围', group), field('从', from), field('到', until), answer.node,
        h('div', {class: 'actions wide'}, submit, deep), h('p', {class: 'hint wide'}, '“深入查找”由 AI 分步查找全部内容，适合“为什么改了”这类问题，最多 5 步，费用较高。'));
      return [panel('查找与提问', '在群聊原话、历史记录和资料中查找。编号按完整内容匹配，D12 不会找到 D120。', node), panel('结果', null, output)];
    }
  });
})();
