'use strict';
Admin.addTab({
  id: 'ai', title: 'AI 助手',
  async render() {
    const {h, api, run, notice, field, checkbox, panel, table, time, tag} = Admin;
    const {settings, jobs} = await api('/api/admin/ai');
    const input = (value, props = {}) => h('input', {value: value || '', maxLength: 191, ...props});

    const baseUrl = input(settings.baseUrl, {required: true, maxLength: 500});
    const apiKey = input('', {type: 'password', maxLength: 4096, autocomplete: 'new-password',
      placeholder: settings.hasKey ? '已保存，留空表示不修改' : '尚未填写'});
    const chatModel = input(settings.chatModel, {required: true, maxLength: 160});
    const imageModel = input(settings.imageModel, {maxLength: 160});
    const codeModel = input(settings.codeModel, {maxLength: 160});
    const bot = input(settings.botWechatId, {placeholder: 'wxid_...'});
    const reply = checkbox('有人 @ 机器人时生成回复', settings.replyEnabled);
    const approval = checkbox('回复需要管理员审核后才能发送', settings.requireApproval);
    const clear = checkbox('清除已保存的 AI Key', false);

    const values = () => ({
      baseUrl: baseUrl.value, chatModel: chatModel.value, imageModel: imageModel.value,
      codeModel: codeModel.value, botWechatId: bot.value, replyEnabled: reply.input.checked,
      requireApproval: approval.input.checked, clearApiKey: clear.input.checked,
      ...(apiKey.value ? {apiKey: apiKey.value} : {})
    });
    const save = h('button', {class: 'btn primary', type: 'submit'}, '保存设置');
    const test = h('button', {class: 'btn', type: 'button', onclick: async () => {
      // The form is kept as typed, so the page is not refreshed here.
      test.disabled = true;
      notice('正在测试连接…');
      try {
        const result = await api('/api/admin/ai/test', 'POST', values());
        notice('连接成功，模型：' + result.model);
      } catch (error) {
        notice(error.message, true);
      } finally {
        test.disabled = false;
      }
    }}, '测试连接');
    const settingsForm = h('form', {class: 'form', onsubmit: event => {
      event.preventDefault();
      if (!approval.input.checked && settings.requireApproval
        && !confirm('关闭审核后，AI 回复会直接发到微信群，不再经过人工确认。确定关闭？')) return;
      run(() => api('/api/admin/ai', 'PUT', values()), 'AI 设置已保存', save);
    }},
      field('AI 地址', baseUrl, '兼容 OpenAI 的接口地址，通常以 /v1 结尾。'),
      field('AI Key', apiKey, '加密保存，不会再次显示。更换地址时需要重新填写。'),
      field('聊天模型', chatModel), field('机器人微信 ID', bot, '登录 WeRC 的微信号对应的 ID，不是昵称。'),
      field('图片模型', imageModel, '预留，当前没有功能使用。'), field('代码模型', codeModel, '预留，当前没有功能使用。'),
      h('div', {class: 'wide checks'}, reply.node, approval.node, settings.hasKey ? clear.node : null),
      h('div', {class: 'actions wide'}, save, test));

    const status = {queued: ['等待生成', ''], processing: ['生成中', ''], completed: ['已处理', 'ok'], failed: ['失败', 'bad']};
    const missing = [!settings.hasKey && 'AI Key', !settings.botWechatId && '机器人微信 ID'].filter(Boolean);
    return [
      panel('AI 设置', missing.length ? '还需要填写：' + missing.join('、') + '。填写前不会生成回复。'
        : '生成的回复在“审核发送”中处理。', settingsForm),
      panel('最近的回复任务', '只处理已登记且采集中的群。',
        table(['时间', '群', '消息', '状态', '原因'], jobs.map(j => {
          const [label, kind] = status[j.status] || [j.status, ''];
          return [time(j.updatedAt), j.groupName, (j.contentText || '').slice(0, 120), tag(label, kind), j.lastError];
        }), '还没有回复任务。'))
    ];
  }
});
