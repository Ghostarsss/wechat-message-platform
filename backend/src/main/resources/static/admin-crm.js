'use strict';
const Crm = (() => {
  const {h, api, notice, button, field, select, panel, table} = Admin;
  const post = (action, body) => api('/api/admin/crm/' + action, 'POST', body);
  const label = c => [c.fullName, c.customerName, c.department, c.jobTitle, c.jobLevel].filter(Boolean).join(' · ');

  async function names(users, cache) {
    const ids = [...new Set(users.filter(Boolean))];
    try {
      for (let i = 0; i < ids.length; i += 500) {
        const usernames = ids.slice(i, i + 500);
        const rows = await post('names', {usernames});
        usernames.forEach(id => cache.delete(id));
        rows.forEach(row => cache.set(row.wechatId, row));
      }
    } catch (error) {
      notice('客户档案加载失败：' + error.message, true);
    }
  }

  async function edit(target, changed) {
    const dialog = h('dialog', {class:'ws-moment', 'aria-label':'客户档案'}, '正在读取档案…');
    document.body.append(dialog);
    dialog.addEventListener('close', () => dialog.remove(), {once:true});
    dialog.showModal();
    let data;
    try { data = await post('profile', target); }
    catch (error) {
      dialog.replaceChildren(h('p', {role:'alert'}, error.message), button('关闭', () => dialog.close()));
      return;
    }
    if (!dialog.open) return;
    const c = data.contact || {};
    const version = {id:c.id, revision:c.revision};
    const errorBox = h('p', {role:'alert', class:'notice error', hidden:true});
    let saving = false;
    dialog.oncancel = e => { if (saving) e.preventDefault(); };
    const close = button('取消', () => dialog.close());
    const save = h('button', {type:'submit', class:'btn primary'}, c.id ? '保存修改' : '保存并绑定');
    async function submit(action, body) {
      if (saving) return;
      saving = true;
      save.disabled = close.disabled = true;
      try { await post(action, body); }
      catch (error) {
        errorBox.hidden = false;
        errorBox.textContent = error.message;
        saving = save.disabled = close.disabled = false;
        return;
      }
      dialog.close();
      notice(body.unbind ? '已解除微信绑定，联系人档案已保留。' : '客户档案已保存。');
      await changed();
    }
    const inputs = {};
    const companies = h('datalist', {id:'crm-customers'}, data.customers.map(x => h('option', {value:x.customerName})));
    const fields = [
      ['customerName','客户名称（必填）',191,{required:true, list:companies.id, placeholder:'输入或选择已有公司'}],
      ['fullName','姓名（必填）',100,{required:true, placeholder:'例如：王明'}],
      ['department','部门',100,{placeholder:'例如：采购部'}], ['jobTitle','职务',100,{placeholder:'例如：采购总监'}],
      ['jobLevel','职级',64,{placeholder:'例如：M3、处级'}], ['phone','电话',40,{type:'tel'}],
      ['email','邮箱',254,{type:'email'}], ['notes','业务备注',1000,{rows:3}]
    ].map(([key,title,maxLength,props]) => {
      inputs[key] = h(key === 'notes' ? 'textarea' : 'input', {maxLength, value:c[key] || '', ...props});
      return field(title, inputs[key], key === 'customerName' ? '相同名称归入同一客户。修改只影响此联系人。' : '',
        ['customerName','notes','email'].includes(key));
    });
    const details = h('div', {class:'form wide'}, fields);
    const existing = select([{value:'',label:'新建联系人'}, ...data.available.map(x => ({value:x.id,label:label(x)}))]);
    existing.onchange = () => {
      details.hidden = !!existing.value;
      Object.values(inputs).forEach(input => input.disabled = !!existing.value);
      save.textContent = existing.value ? '绑定已有联系人' : '保存并绑定';
    };
    const unbind = c.boundId ? button('解除绑定', () => {
      if (confirm('解除“' + c.fullName + '”的微信绑定？客户和联系人资料将保留。')) {
        submit('binding', {...version, unbind:true});
      }
    }) : null;
    const form = h('form', {class:'form', onsubmit:e => {
      e.preventDefault();
      const old = data.available.find(x => String(x.id) === existing.value);
      if (old) return submit('binding', {...target, id:old.id, revision:old.revision});
      const values = Object.fromEntries(Object.entries(inputs).map(([key,input]) => [key,input.value.trim()]));
      submit('save', {...(c.id ? version : target), ...values});
    }}, data.available.length ? field('绑定方式', existing, '仅列出尚未绑定微信的联系人。', true) : null,
      companies, details, h('div', {class:'actions wide'}, save, unbind));
    dialog.replaceChildren(h('div', {class:'item-head'}, h('h2', {}, c.id ? '编辑客户档案' : '绑定客户'), close),
      h('p', {class:'hint'}, c.id && !c.boundId ? '未绑定微信' : '微信：' + (target.wechatName || c.wechatName || '未知用户')),
      h('p', {class:'hint'}, '只在本平台保存，不修改微信通讯录。'), form, errorBox);
    inputs.customerName.focus();
  }

  Admin.addTab({id:'crm', title:'客户档案', async render() {
    const contacts = await api('/api/admin/crm/contacts');
    const search = h('input', {type:'search',placeholder:'客户、姓名、微信名、部门、职务或职级', 'aria-label':'搜索客户档案'});
    const results = h('div', {});
    function draw() {
      const query = search.value.trim().toLowerCase();
      const rows = contacts.filter(c => (label(c) + ' ' + (c.wechatName || '')).toLowerCase().includes(query));
      results.replaceChildren(h('p', {class:'meta'}, new Set(rows.map(c => c.customerName)).size + ' 家客户 · ' + rows.length + ' 位联系人'),
        table(['客户名称','姓名','部门','职务','职级','绑定时微信名','操作'], rows.map(c => [c.customerName,c.fullName,
          c.department,c.jobTitle,c.jobLevel,c.boundId ? c.wechatName || '已绑定' : '未绑定',
          button('查看 / 编辑', () => edit({id:c.id}, Admin.refresh))]), query ? '未找到匹配的联系人。' : '还没有联系人。请从朋友圈点击“绑定客户”。'));
    }
    search.oninput = draw;
    draw();
    return panel('客户档案','在朋友圈点击作者旁的“绑定客户”，或在动态详情中点击互动人的名字。',
      h('div',{class:'actions'}, h('div',{class:'field crm-search'}, search), h('a',{href:'#moments'},'前往朋友圈')), results);
  }});
  return {edit, names, label};
})();
