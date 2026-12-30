'use strict';
(() => {
let section = 'groups';
Admin.addTab({
  id: 'groups', title: '群与项目',
  async render() {
    const {h, api, run, notice, field, checklist, form, panel, table, time, tag, button} = Admin;
    const [groups, found, projects, status] = await Promise.all([
      api('/api/admin/groups'), api('/api/admin/groups/candidates'), api('/api/admin/projects'),
      api('/api/collector/status')]);
    const candidates = found.items;
    // 本机直连时，正在采集的账号才是权威值；旧候选记录可能来自换账号之前。
    const liveAccount = status && status.accountId ? status.accountId : '';
    const projectOptions = projects.map(p => ({value: p.id, label: p.name + '（' + p.code + '）'}));

    const code = h('input', {required: true, maxLength: 80, placeholder: 'YARD-2026-01'});
    const name = h('input', {required: true, maxLength: 160});
    const projectForm = form('创建项目', [field('项目代号', code), field('项目名称', name)],
      () => api('/api/admin/projects', 'POST', {code: code.value, name: name.value}), '项目已创建');

    const account = h('input', {required: true, maxLength: 128,
      value: liveAccount || groups[0]?.accountId || candidates[0]?.accountId || ''});
    const conversation = h('input', {required: true, maxLength: 191, placeholder: 'xxx@chatroom'});
    const groupName = h('input', {required: true, maxLength: 255});
    const days = h('input', {type: 'number', min: 1, max: 3650});
    const linked = checklist(projectOptions);
    const groupForm = form('登记群聊', [
      field('WeRC 账号 ID', account, liveAccount
        ? '已填入当前正在采集的账号。换过账号后不要再用旧账号登记，否则消息会被跳过。'
        : '本机没有在采集时，可手动填写 WeRC 提供的账号 ID。'),
      field('群 ID', conversation), field('群名称', groupName),
      field('保留天数', days, '留空表示永久保留。填写后，超过天数的消息和附件会被自动删除。'),
      h('div', {class: 'wide'}, h('p', {class: 'hint'}, '关联项目'), linked.node)
    ], () => api('/api/admin/groups', 'POST', {
      accountId: account.value, conversationId: conversation.value, displayName: groupName.value,
      retentionDays: days.value ? Number(days.value) : null, projectIds: linked.ids()
    }), '群聊已登记');

    const candidateTable = table(['群 ID', '已发现', '登记前已保存', '最近消息', ''], candidates.map(c => [
      c.conversationId, String(c.seenCount ?? 0), String(c.messageCount), time(c.lastSeenAt), button('填入登记表单', () => {
        conversation.value = c.conversationId;
        if (liveAccount && c.accountId && c.accountId !== liveAccount) {
          // 候选可能来自换账号之前的旧记录，不能直接盖掉当前采集账号。
          account.value = liveAccount;
          notice('这个候选是用旧账号 ' + c.accountId + ' 记录的，账号已按当前采集账号填入，请核对这个群在当前账号下可见。');
        } else {
          account.value = c.accountId || account.value;
        }
        groupName.focus();
        groupForm.scrollIntoView({block:'center'});
      })]), '没有待登记的群。');
    const discovery = button(found.discoveryEnabled ? '关闭发现新群' : '开启发现新群', e => run(
      () => api('/api/admin/groups/discovery', 'PUT', {enabled: !found.discoveryEnabled}),
      found.discoveryEnabled ? '已关闭，并清除了候选记录' : '已开启', e.target));

    const items = groups.map(g => {
      const picked = checklist(projectOptions, g.projects.map(p => p.id));
      const rename = h('input', {value: g.displayName, maxLength: 255, 'aria-label': '群名称'});
      const other = liveAccount && g.accountId !== liveAccount;
      return h('div', {class: 'item wf-group'},
        h('div', {class: 'item-head'},
          h('div', {}, h('h3', {}, g.displayName), h('div', {class: 'meta'}, g.conversationId)),
          h('div', {class:'actions'}, other ? tag('其他账号') : null,
            tag(g.collectionEnabled ? (other ? '已启用' : '采集中') : '已暂停', g.collectionEnabled ? 'ok' : 'warn'),
            button(g.collectionEnabled ? '暂停采集' : '恢复采集', e => {
              if (g.collectionEnabled && !confirm('暂停后，这个群的新消息不会保存，恢复采集后也不会自动补回。确定暂停？')) return;
              run(() => api('/api/admin/groups/' + g.id + '/enabled', 'PUT', {enabled: !g.collectionEnabled}),
                g.collectionEnabled ? '已暂停采集' : '已恢复采集', e.target);
            }))),
        h('div', {class:'meta'}, '账号 ' + g.accountId),
        h('details', {},
          h('summary', {}, '编辑群名与项目 · ' + (g.projects.map(p => p.name).join('、') || '未关联')),
          h('div', {class:'wf-editor'}, field('群名称', rename),
            button('保存名称', e => run(() => api('/api/admin/groups/' + g.id, 'PUT', {displayName: rename.value}), '群名称已保存', e.target))),
          h('div', {class:'wf-editor'}, picked.node,
            button('保存项目', e => run(() => api('/api/admin/groups/' + g.id + '/projects', 'PUT', {projectIds: picked.ids()}), '关联项目已保存', e.target)))));
    });

    const filter = h('input', {type:'search', placeholder:'查找群名、群 ID、账号或项目', 'aria-label':'筛选已登记群聊'});
    const empty = h('p', {class:'empty', hidden:items.length > 0}, items.length ? '无匹配群聊，请更换关键词。' : '还没有登记群聊。');
    filter.oninput = () => {
      const q = filter.value.trim().toLowerCase();
      items.forEach((el, i) => {
        const g = groups[i];
        el.hidden = ![g.displayName, g.conversationId, g.accountId, ...g.projects.map(p => p.name)]
          .some(v => String(v).toLowerCase().includes(q));
      });
      empty.hidden = items.some(el => !el.hidden);
    };
    const listing = panel('已登记群聊', '只自动保存采集中的群聊消息。补回旧记录请使用历史导入。',
      h('div', {class:'wf-editor'}, h('div', {class:'field'}, filter), button('登记群聊', () => choose('register'), 'primary')),
      items, empty);
    const registration = h('div', {}, panel('待登记的群', found.discoveryEnabled
        ? '正在记录未登记群的 ID 和消息数，不保存名称和内容。登记完成后建议关闭。'
        : '开启后，会记录有新消息的未登记群的 ID，方便登记。不保存名称和内容。', [discovery, candidateTable]),
      panel('登记群聊', '从候选群填入，或直接填写群 ID。', groupForm));
    const projectsView = h('div', {}, panel('项目', '在已登记群聊中编辑关联项目。群与项目可以多对多关联。',
        table(['代号', '名称', '关联群', '已归类消息'], projects.map(p => [p.code, p.name, String(p.groupCount), String(p.messageCount)]), '还没有项目。')),
      panel('新增项目', null, projectForm));
    const views = {groups:listing, register:registration, projects:projectsView};
    const labels = {groups:'群聊 · ' + groups.length, register:'登记群聊 · ' + candidates.length + ' 待登记', projects:'项目 · ' + projects.length};
    const tabs = Object.keys(views).map(key => button(labels[key], () => choose(key)));
    function choose(key) {
      section = key;
      Object.keys(views).forEach((id, i) => {
        views[id].hidden = id !== key;
        tabs[i].setAttribute('aria-pressed', String(id === key));
      });
    }
    choose(section);
    return h('div', {class:'wf-page'}, h('div', {class:'wf-nav', role:'group', 'aria-label':'群与项目管理'}, tabs), Object.values(views));
  }
});
})();
