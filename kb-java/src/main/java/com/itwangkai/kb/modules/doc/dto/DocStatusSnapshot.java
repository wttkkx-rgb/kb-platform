package com.itwangkai.kb.modules.doc.dto;

/**
 * 状态接口的返回值 = 响应体 + 它的校验器（ETag）。
 *
 * <p><b>为什么要多包一层，而不是让 Controller 自己算 ETag</b>：算 ETag 要用到
 * {@code index_version}，而 {@link DocStatusVO} 里没有它（§3.5.7 的字段表只有六项，
 * 不擅自加第七项去改契约）。Controller 手上有的是 VO，再查一次库只为拿一个版本号
 * 是不能接受的 —— 这是一个每 2 秒被轮询一次的接口。
 *
 * <p>所以由已经拿着 {@code DocStatusRow} 的 Service 顺手把 ETag 算出来一起返回。
 * 两个字段是同一份数据的两种用途（给人看 / 给缓存判等），放在一起就不会出现
 * "响应体说 READY、ETag 还是上一版的"这种自相矛盾。
 *
 * <p><b>ETag 里必须带 {@code indexVersion}</b>，不能只用 {@code 状态 + 切片数}：
 * 一版文档可能走完 {@code READY(12) → 重建 → PENDING(0) → READY(12)} 整个循环，
 * 而两次轮询之间如果刚好跨过中间态，客户端看到的 {@code (READY, 12)} 与缓存里的一模一样 ——
 * 它会拿到 304 并继续用旧数据，可实际内容已经不是同一版了。
 *
 * @param etag   弱 ETag，形如 {@code W/"1847...-READY-1-12"}，已含 {@code W/} 与引号，
 *               可直接塞进响应头；<b>不要</b>再交给会二次加引号的方法
 * @param status 响应体
 */
public record DocStatusSnapshot(String etag, DocStatusVO status) {
}
