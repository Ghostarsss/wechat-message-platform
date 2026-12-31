'use strict';
/* Moments tab: reads the collector's local SNS cache via
   /api/admin/moments/live (+ /live/detail, /authors). account_id and
   the collector live-window view_id are handled server-side (the
   backend prepares and caches the view), so nothing is entered here.
   Media bytes are proxied via /api/admin/moments/media (collector
   /moments/media + /media/content; token needs media:read too). */
Admin.addTab({
  id: 'moments', title: '朋友圈',
  async render() {
    const {h, api, notice, field, select, checkbox, panel, tag, button} = Admin;
    /* 分页：采集端一页固定 30 条（cursor 向前翻），前端缓冲已拉取的
       行但只渲染当前页 10 条，媒体元素也只存在于当前页，避免无限
       追加把 DOM 和媒体请求拖垮。翻到缓冲末尾才拉下一采集端页。 */
    const PAGE_SIZE = 10;
    let cursor = null;
    let loading = false;
    let rowsAll = [];
    let pageIndex = 0;
    let scannedTotal = 0;

    const author = select([{value: '', label: '全部作者'}]);
    const authorHint = h('small', {}, '点开作者框时再加载候选（不拖慢列表首屏）。');
    const keyword = h('input', {maxLength: 512, autocomplete: 'off', placeholder: '正文关键词，可留空'});
    const enterprise = checkbox('仅企业微信联系人', false);

    const status = h('p', {class: 'hint'}, '');
    const list = h('div', {});
    const detailBox = h('div', {});
    const prevBtn = button('上一页', () => turnPage(-1));
    const nextBtn = button('下一页', () => turnPage(1));
    const pageLabel = h('span', {class: 'meta'}, '');
    prevBtn.disabled = true;
    nextBtn.disabled = true;

    const fmtTs = ts => ts ? new Date(ts * 1000).toLocaleString('zh-CN', {hour12: false}) : '—';
    const validName = (name, id) => name?.trim() && name.trim() !== id && !/^wxid_\w+$/i.test(name.trim())
      ? name.trim() : '';
    const wechatName = user => validName(user?.display_name, user?.username)
      || validName(user?.nickname, user?.username) || '未知用户';
    const contacts = new Map();
    let detailMoment;
    let candidates = [];
    const displayName = user => contacts.get(user?.username)?.fullName || wechatName(user);

    function resolveContacts(rows) {
      const users = [];
      for (const row of rows) {
        users.push(row.anchor?.username);
        const details = row.content?.details || {};
        for (const item of [...(details.likes || []), ...(details.comments || [])]) {
          users.push(item.username, item.reply_username);
        }
      }
      return Crm.names(users, contacts);
    }

    function editContact(user) {
      const username = user.username;
      return Crm.edit({username, wechatName:wechatName(user)}, async () => {
        await Crm.names([username], contacts);
        renderPage();
        if (drawer.open && detailMoment) {
          const top = drawer.scrollTop;
          renderDetail(detailMoment);
          drawer.scrollTop = top;
        }
        if (candidates.length) renderAuthors();
      });
    }

    function authorInfo(user) {
      const contact = contacts.get(user?.username);
      return h('div', {}, h('div', {class:'actions'}, h('strong', {}, displayName(user)),
        user?.username?.endsWith('@openim') ? tag('企业微信', 'ok') : null,
        user?.username ? button(contact ? '编辑档案' : '绑定客户', () => editContact(user)) : null),
        contact ? h('div', {class:'meta'}, [contact.customerName,contact.department,contact.jobTitle,contact.jobLevel,
          wechatName(user) !== '未知用户' ? '微信：' + wechatName(user) : ''].filter(Boolean).join(' · ')) : null);
    }

    function person(user) {
      if (!user.username) return displayName(user);
      const contact = contacts.get(user.username);
      return h('button', {type:'button', class:'crm-person', onclick:() => editContact(user),
        title:contact ? Crm.label(contact) : '绑定客户'}, displayName(user));
    }

    function mediaUrl(anchor, m, variant, download) {
      const q = new URLSearchParams({id: anchor.id, rowId: anchor.row_id,
        username: anchor.username, slot: m.slot, variant});
      if (download) q.set('download', '1');
      return '/api/admin/moments/media?' + q;
    }

    /* 媒体经后台代理采集端 /moments/media 载入后转发（需令牌
       moments:read + media:read）；kind=6 为视频，其余按图片渲染，
       加载失败时显示占位说明。 */
    function mediaGrid(moment, detail) {
      const media = moment?.content?.details?.media;
      if (!media?.length || !moment.anchor) return null;
      return h('div', {class: 'actions'}, media.map(m => {
        const isVideo = m.kind === 6;
        const cell = h('div', {});
        const fail = () => cell.replaceChildren(h('span', {class: 'tag'},
          '媒体 ' + (m.slot + 1) + ' 加载失败（采集端未载入或令牌缺 media:read）'));
        if (isVideo) {
          /* 列表页不预载视频本体（只载封面 poster），点播放才按
             Range 拉流；详情页预载元数据。 */
          const video = h('video', {controls: true, playsInline: true,
            preload: detail ? 'metadata' : 'none',
            poster: mediaUrl(moment.anchor, m, 'thumbnail'),
            style: 'max-width:' + (detail ? '480px' : '240px') + ';max-height:320px;display:block'});
          video.src = mediaUrl(moment.anchor, m, 'original');
          video.onerror = fail;
          cell.append(video);
        } else {
          const img = h('img', {alt: m.title || ('媒体 ' + (m.slot + 1)), loading: 'lazy',
            style: 'max-width:' + (detail ? '320px' : '160px') + ';max-height:240px;display:block;cursor:pointer'});
          img.src = mediaUrl(moment.anchor, m, detail ? 'original' : 'thumbnail');
          /* 缩略图载入失败时回退原图一次（详情原图能看而列表
             缩略图失败时不至于整格空白），原图再失败才占位。 */
          let fellBack = detail;
          img.onerror = () => {
            if (!fellBack) {
              fellBack = true;
              img.src = mediaUrl(moment.anchor, m, 'original');
            } else {
              fail();
            }
          };
          img.onclick = () => window.open(mediaUrl(moment.anchor, m, 'original'), '_blank');
          cell.append(img);
        }
        cell.append(h('div', {class: 'actions'},
          h('a', {href: mediaUrl(moment.anchor, m, 'original', true)}, '下载'),
          m.live_photo ? h('a', {href: mediaUrl(moment.anchor, m, 'live_video'),
            target: '_blank', rel: 'noopener noreferrer'}, '实况视频') : null,
          m.live_photo ? h('a', {href: mediaUrl(moment.anchor, m, 'live_video', true)},
            '下载实况') : null,
          h('span', {class: 'meta'},
            (isVideo ? '视频' : '图片') + (m.live_photo ? ' · 实况图' : '')
            + (m.width && m.height ? ' · ' + m.width + '×' + m.height : '')
            + (m.duration ? ' · 时长 ' + m.duration : ''))));
        return cell;
      }));
    }

    function interactionLines(items, kind, all) {
      if (!items?.length) return h('p', {class: 'meta'}, kind === 'like' ? '暂无缓存点赞。' : '暂无缓存评论。');
      const nick = new Map((all || items).map(v => [v.username, wechatName(v)]));
      const sorted = [...items].sort((a, b) => (a.timestamp || 0) - (b.timestamp || 0));
      return h('div', {}, sorted.map(v => h('p', {class: 'body-text'},
        person(v),
        v.reply_username ? [' 回复 ', person({username:v.reply_username, display_name:v.reply_display_name,
          nickname:nick.get(v.reply_username)})] : null,
        (v.text ? '：' + v.text : (kind === 'like' ? ' 点了赞' : ''))
        + (v.image_count ? ' [' + v.image_count + '张图片]' : '')
        + (v.emoji_count ? ' [' + v.emoji_count + '个表情]' : '')
        + (v.deleted === true ? '（缓存标记已删除）' : '')
        + (v.timestamp ? ' · ' + fmtTs(v.timestamp) : ''))));
    }

    const drawer = h('dialog', {class:'ws-moment', 'aria-label':'动态详情'},
      h('div', {class:'item-head'}, h('h2', {}, '动态详情'), button('关闭', () => drawer.close())), detailBox);
    drawer.addEventListener('close', () => detailBox.replaceChildren());
    function renderDetail(moment) {
      detailMoment = moment;
      const c = moment?.content;
      const d = c?.details || {};
      const location = d.location && Object.keys(d.location).length
        ? Object.entries(d.location).map(([k, v]) => k + '：' + v).join(' · ') : null;
      detailBox.replaceChildren(h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          authorInfo(moment?.anchor),
          h('span', {class: 'meta'}, fmtTs(c?.timestamp) + ' · ID ' + (moment?.anchor?.id || '—'))),
        c ? null : h('p', {class: 'meta'}, '这条动态内容未解析（' + (moment?.content_status || '未知状态') + '）。'),
        d.title ? h('p', {class: 'body-text'}, d.title) : null,
        c?.text ? h('p', {class: 'body-text'}, c.text) : null,
        d.description ? h('p', {class: 'body-text'}, d.description) : null,
        mediaGrid(moment, true),
        location ? h('p', {class: 'meta'}, '位置：' + location) : null,
        d.source_name ? h('p', {class: 'meta'}, '来源：' + d.source_name) : null,
        d.link ? h('p', {class: 'meta'}, '链接：', h('a', {href: d.link, target: '_blank', rel: 'noopener noreferrer'}, d.link)) : null,
        h('h3', {}, '点赞（' + (d.likes?.length ?? c?.cached_like_count ?? 0) + '）'),
        interactionLines(d.likes, 'like', [...(d.likes || []), ...(d.comments || [])]),
        h('h3', {}, '评论（' + (d.comments?.length ?? c?.cached_comment_count ?? 0) + '）'),
        interactionLines(d.comments, 'comment', [...(d.likes || []), ...(d.comments || [])])));
      if (drawer.isConnected && !drawer.open) drawer.showModal();
      drawer.scrollTop = 0;
    }

    async function showDetail(snsId, control) {
      if (control) control.disabled = true;
      try {
        const moment = await api('/api/admin/moments/live/detail', 'POST',
          {snsId: String(snsId)});
        await resolveContacts([moment]);
        renderDetail(moment);
      } catch (error) {
        notice('读取动态详情失败：' + error.message, true);
      } finally {
        if (control) control.disabled = false;
      }
    }

    function card(moment) {
      const c = moment?.content;
      const d = c?.details || {};
      const text = c?.text || d.title || d.description || '';
      return h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          authorInfo(moment?.anchor),
          h('span', {class: 'meta'}, fmtTs(c?.timestamp))),
        text ? h('p', {class: 'body-text'}, text)
          : h('p', {class: 'meta'}, c ? '（无文字内容）' : '内容未解析（' + (moment?.content_status || '未知状态') + '）'),
        mediaGrid(moment, false),
        h('div', {class: 'meta'},
          '媒体 ' + (c?.media_count ?? d.media?.length ?? 0)
          + ' · 赞 ' + (c?.cached_like_count ?? d.likes?.length ?? 0)
          + ' · 评论 ' + (c?.cached_comment_count ?? d.comments?.length ?? 0)),
        d.likes?.length ? h('p', {class: 'meta'}, '♥ ', d.likes.map((v,i) => [i ? '、' : '', person(v)])) : null,
        d.comments?.length ? h('div', {},
          interactionLines(d.comments.slice(0, 3), 'comment', d.comments),
          d.comments.length > 3 ? h('p', {class: 'meta'},
            '还有 ' + (d.comments.length - 3) + ' 条评论，点“查看详情”看全部。') : null) : null,
        h('div', {class: 'actions'},
          button('查看详情', e => showDetail(moment.anchor.id, e.target))));
    }

    function renderPage() {
      const pageRows = rowsAll.slice(pageIndex * PAGE_SIZE, (pageIndex + 1) * PAGE_SIZE);
      if (!pageRows.length) {
        list.replaceChildren(h('p', {class: 'empty'},
          '本地朋友圈缓存里没有符合条件的动态。在微信里刷一下朋友圈更新本地缓存后再查。'));
      } else {
        list.replaceChildren(...pageRows.map(card));
      }
      const loadedPages = Math.max(1, Math.ceil(rowsAll.length / PAGE_SIZE));
      pageLabel.textContent = '第 ' + (pageIndex + 1) + ' 页'
        + (cursor ? '（后面还有）' : ' / 共 ' + loadedPages + ' 页');
      prevBtn.disabled = loading || pageIndex === 0;
      nextBtn.disabled = loading
        || ((pageIndex + 1) * PAGE_SIZE >= rowsAll.length && !cursor);
      status.textContent = '本页 ' + pageRows.length + ' 条，已拉取 ' + rowsAll.length + ' 条'
        + (scannedTotal ? '（扫描缓存 ' + scannedTotal + ' 条）' : '')
        + (cursor ? '，下一页继续拉取。' : '，没有更多了。');
    }

    /* 拉一采集端页（30 条）进缓冲；first 时按当前筛选重新开始。 */
    async function fetchPage(first) {
      const body = first
        ? {query: {
            text: keyword.value.trim() || null,
            author: author.value || null,
            authorEnterpriseOnly: enterprise.input.checked}}
        : {cursor};
      const page = await api('/api/admin/moments/live', 'POST', body);
      await resolveContacts(page?.rows || []);
      rowsAll.push(...(page?.rows || []));
      scannedTotal += page?.scanned || 0;
      cursor = page?.next || null;
    }

    async function load(first) {
      if (loading) return;
      loading = true;
      if (first) {
        cursor = null;
        rowsAll = [];
        pageIndex = 0;
        scannedTotal = 0;
        list.replaceChildren(h('p', {class: 'empty'}, '正在读取朋友圈…'));
        detailBox.replaceChildren();
      }
      status.textContent = '正在读取…';
      prevBtn.disabled = true;
      nextBtn.disabled = true;
      try {
        await fetchPage(first);
        renderPage();
      } catch (error) {
        if (first) list.replaceChildren(h('p', {class: 'empty'}, '朋友圈读取失败。'));
        status.textContent = '';
        notice('读取朋友圈失败：' + error.message, true);
        renderPageButtonsOnly();
      } finally {
        loading = false;
        if (rowsAll.length) renderPage();
      }
    }

    function renderPageButtonsOnly() {
      prevBtn.disabled = pageIndex === 0;
      nextBtn.disabled = (pageIndex + 1) * PAGE_SIZE >= rowsAll.length && !cursor;
    }

    async function turnPage(delta) {
      if (loading) return;
      if (delta < 0) {
        if (pageIndex > 0) { pageIndex--; renderPage(); }
        return;
      }
      if ((pageIndex + 1) * PAGE_SIZE < rowsAll.length) {
        pageIndex++;
        renderPage();
        return;
      }
      if (!cursor) return;
      /* 缓冲用完才拉下一采集端页（30 条 = 3 个前端页）。 */
      loading = true;
      status.textContent = '正在读取下一页…';
      prevBtn.disabled = true;
      nextBtn.disabled = true;
      try {
        await fetchPage(false);
        if ((pageIndex + 1) * PAGE_SIZE < rowsAll.length) pageIndex++;
        renderPage();
      } catch (error) {
        notice('读取下一页失败：' + error.message, true);
      } finally {
        loading = false;
        renderPage();
      }
    }

    const searchBtn = button('查询朋友圈', () => load(true), 'primary');
    const authorOption = a => ({
      value: a.username,
      label: (contacts.has(a.username) ? Crm.label(contacts.get(a.username)) : displayName(a))
        + (a.enterprise ? ' · 企业微信' : '') + ' · ' + a.count + ' 条'});
    function renderAuthors() {
      const chosen = author.value;
      author.replaceChildren(...[{value: '', label: '全部作者'}, ...candidates.map(authorOption)]
        .map(o => h('option', {value: o.value}, o.label)));
      author.value = chosen;
    }
    async function loadAuthors() {
      try {
        const data = await api('/api/admin/moments/authors');
        candidates = data?.authors || [];
        await Crm.names(candidates.map(a => a.username), contacts);
        renderAuthors();
        authorHint.textContent = '候选来自本地缓存朋友圈聚合（扫描 ' + (data?.scanned ?? 0) + ' 条'
          + (data?.complete === false ? '，未扫完，可能还有更多作者' : '') + '）。';
      } catch (error) {
        authorHint.textContent = '作者候选加载失败：' + error.message + '（仍可查全部作者）';
      }
    }

    const filters = h('form', {class: 'form', onsubmit: e => { e.preventDefault(); load(true); }},
      h('label', {class: 'field'}, '作者', author, authorHint),
      field('关键词', keyword),
      h('div', {class: 'field'}, enterprise.node),
      h('div', {class: 'actions wide'}, searchBtn, prevBtn, pageLabel, nextBtn));

    /* 作者候选按需加载：首次点开作者框才聚合，不与首屏列表抢采集端。 */
    author.addEventListener('focus', () => loadAuthors(), {once: true});
    queueMicrotask(() => load(true));

    return panel('朋友圈', '仅显示本机缓存的动态、评论和点赞。', filters,
      h('details', {}, h('summary', {}, '查看权限说明'), h('p', {class:'hint'},
        '读取动态需要 moments:read，显示好友备注和昵称需要 friends:read，查看或下载图片和视频需要 media:read。')), status, list, drawer);
  }
});
