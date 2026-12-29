'use strict';
/* Moments tab: reads the collector's local SNS cache via
   /api/admin/moments/live (+ /live/detail, /authors). account_id and
   the collector live-window view_id are handled server-side (the
   backend prepares and caches the view), so nothing is entered here.
   Media entries carry no URLs (collector whitelist), so they render
   as placeholders. */
Admin.addTab({
  id: 'moments', title: '朋友圈',
  async render() {
    const {h, api, notice, field, select, checkbox, panel, tag, button} = Admin;
    let cursor = null;
    let loading = false;

    const author = select([{value: '', label: '全部作者'}]);
    const authorHint = h('small', {}, '正在加载作者候选…');
    const keyword = h('input', {maxLength: 512, autocomplete: 'off', placeholder: '正文关键词，可留空'});
    const enterprise = checkbox('仅企业微信联系人', false);

    const status = h('p', {class: 'hint'}, '');
    const list = h('div', {});
    const detailBox = h('div', {});
    const moreBtn = button('加载更多', () => load(false));
    moreBtn.hidden = true;

    const fmtTs = ts => ts ? new Date(ts * 1000).toLocaleString('zh-CN', {hour12: false}) : '—';
    const authorLabel = username => username
      ? username + (username.endsWith('@openim') ? '（企业微信）' : '') : '未知作者';

    function mediaPlaceholder(media) {
      if (!media?.length) return null;
      return h('div', {class: 'actions'}, media.map(m => h('span', {class: 'tag'},
        '媒体 ' + (m.slot + 1) + (m.live_photo ? ' · 实况图' : '')
        + (m.width && m.height ? ' · ' + m.width + '×' + m.height : '')
        + (m.duration ? ' · 时长 ' + m.duration : '')
        + (m.title ? ' · ' + m.title : ''))));
    }

    function interactionLines(items, kind) {
      if (!items?.length) return h('p', {class: 'meta'}, kind === 'like' ? '暂无缓存点赞。' : '暂无缓存评论。');
      return h('div', {}, items.map(v => h('p', {class: 'body-text'},
        (v.nickname || v.username || '未知用户')
        + (v.timestamp ? ' · ' + fmtTs(v.timestamp) : '')
        + (v.deleted === true ? '（缓存标记已删除）' : '')
        + (v.reply_username ? ' 回复 ' + v.reply_username : '')
        + (v.text ? '：' + v.text : '')
        + (v.image_count ? ' [' + v.image_count + '张图片]' : '')
        + (v.emoji_count ? ' [' + v.emoji_count + '个表情]' : ''))));
    }

    function renderDetail(moment) {
      const c = moment?.content;
      const d = c?.details || {};
      const location = d.location && Object.keys(d.location).length
        ? Object.entries(d.location).map(([k, v]) => k + '：' + v).join(' · ') : null;
      detailBox.replaceChildren(h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          h('strong', {}, authorLabel(moment?.anchor?.username)),
          h('span', {class: 'meta'}, fmtTs(c?.timestamp) + ' · ID ' + (moment?.anchor?.id || '—'))),
        c ? null : h('p', {class: 'meta'}, '这条动态内容未解析（' + (moment?.content_status || '未知状态') + '）。'),
        d.title ? h('p', {class: 'body-text'}, d.title) : null,
        c?.text ? h('p', {class: 'body-text'}, c.text) : null,
        d.description ? h('p', {class: 'body-text'}, d.description) : null,
        mediaPlaceholder(d.media),
        d.media?.length ? h('p', {class: 'meta'}, '媒体文件需在采集端桌面版按需载入，后台接口不返回媒体直链。') : null,
        location ? h('p', {class: 'meta'}, '位置：' + location) : null,
        d.source_name ? h('p', {class: 'meta'}, '来源：' + d.source_name) : null,
        d.link ? h('p', {class: 'meta'}, '链接：', h('a', {href: d.link, target: '_blank', rel: 'noopener noreferrer'}, d.link)) : null,
        h('h3', {}, '点赞（' + (d.likes?.length ?? c?.cached_like_count ?? 0) + '）'),
        interactionLines(d.likes, 'like'),
        h('h3', {}, '评论（' + (d.comments?.length ?? c?.cached_comment_count ?? 0) + '）'),
        interactionLines(d.comments, 'comment')));
      detailBox.scrollIntoView({behavior: 'smooth', block: 'nearest'});
    }

    async function showDetail(snsId, control) {
      if (control) control.disabled = true;
      try {
        const moment = await api('/api/admin/moments/live/detail', 'POST',
          {snsId: String(snsId)});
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
          h('strong', {}, authorLabel(moment?.anchor?.username)),
          h('span', {class: 'meta'}, fmtTs(c?.timestamp))),
        text ? h('p', {class: 'body-text'}, text)
          : h('p', {class: 'meta'}, c ? '（无文字内容）' : '内容未解析（' + (moment?.content_status || '未知状态') + '）'),
        mediaPlaceholder(d.media),
        h('div', {class: 'meta'},
          '媒体 ' + (c?.media_count ?? d.media?.length ?? 0)
          + ' · 赞 ' + (c?.cached_like_count ?? d.likes?.length ?? 0)
          + ' · 评论 ' + (c?.cached_comment_count ?? d.comments?.length ?? 0)
          + (moment?.anchor?.username?.endsWith('@openim') ? ' · ' : ''),
          moment?.anchor?.username?.endsWith('@openim') ? tag('企业微信', 'ok') : null),
        h('div', {class: 'actions'},
          button('查看详情', e => showDetail(moment.anchor.id, e.target))));
    }

    async function load(first) {
      if (loading) return;
      loading = true;
      if (first) {
        cursor = null;
        list.replaceChildren(h('p', {class: 'empty'}, '正在读取朋友圈…'));
        detailBox.replaceChildren();
      }
      status.textContent = '正在读取…';
      moreBtn.disabled = true;
      try {
        const body = first
          ? {query: {
              text: keyword.value.trim() || null,
              author: author.value || null,
              authorEnterpriseOnly: enterprise.input.checked}}
          : {cursor};
        const page = await api('/api/admin/moments/live', 'POST', body);
        const rows = page?.rows || [];
        if (first) list.replaceChildren();
        if (!rows.length && first) {
          list.replaceChildren(h('p', {class: 'empty'},
            '本地朋友圈缓存里没有符合条件的动态。在微信里刷一下朋友圈更新本地缓存后再查。'));
        } else {
          list.append(...rows.map(card));
        }
        cursor = page?.next || null;
        moreBtn.hidden = !cursor;
        status.textContent = '已显示 ' + list.querySelectorAll('.item').length + ' 条'
          + (page?.scanned != null ? '（本次扫描 ' + page.scanned + ' 条缓存）' : '')
          + (cursor ? '，可继续加载更多。' : '，没有更多了。');
      } catch (error) {
        if (first) list.replaceChildren(h('p', {class: 'empty'}, '朋友圈读取失败。'));
        status.textContent = '';
        notice('读取朋友圈失败：' + error.message, true);
      } finally {
        loading = false;
        moreBtn.disabled = false;
      }
    }

    const searchBtn = button('查询朋友圈', () => load(true), 'primary');
    const authorOption = a => ({
      value: a.username,
      label: (a.nickname ? a.nickname + '（' + a.username + '）' : a.username)
        + (a.enterprise ? ' · 企业微信' : '') + ' · ' + a.count + ' 条'});
    async function loadAuthors() {
      try {
        const data = await api('/api/admin/moments/authors');
        const chosen = author.value;
        author.replaceChildren(...[{value: '', label: '全部作者'},
          ...(data?.authors || []).map(authorOption)]
          .map(o => h('option', {value: o.value}, o.label)));
        author.value = chosen;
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
      h('div', {class: 'actions wide'}, searchBtn, moreBtn));

    queueMicrotask(() => { loadAuthors(); load(true); });

    return [panel('朋友圈', '读取采集端本地已缓存的朋友圈动态（需采集端令牌具备 moments:read）。手机/微信里没刷到过的动态本地没有。',
      filters, status, list),
      panel('动态详情', '点列表里的“查看详情”后显示文本、媒体、点赞、评论、位置与链接。', detailBox)];
  }
});
