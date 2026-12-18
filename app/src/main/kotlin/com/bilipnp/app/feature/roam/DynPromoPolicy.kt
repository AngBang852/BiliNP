package com.bilipnp.app.feature.roam

/**
 * 「过滤购物推广动态」的纯逻辑判定（单测守护）。
 *
 * 目标：识别关注页/动态页里带购物链接、外卖券、淘口令、清仓特价等推广内容的动态。
 * 纪律：宁可漏放不误杀普通动态；空文本一律不过滤。
 */
internal object DynPromoPolicy {

    /** 菜单行标题（用户指定文案）。 */
    const val TITLE = "过滤购物推广动态"

    /** 电商 / 外卖 / 购物相关域名（包含常见短链）。 */
    private val SHOP_HOSTS = listOf(
        "taobao.com", "tmall.com", "tb.cn", "s.click.taobao.com",
        "jd.com", "3.cn", "jingdong.com",
        "pinduoduo.com", "yangkeduo.com",
        "meituan.com", "meituan.net",
        "ele.me", "eleme.cn",
        "koubei.com", "dianping.com", "1688.com", "alibaba.com",
        "vip.com", "suning.com", "smzdm.com", "youzan.com", "weidian.com",
    )

    private val SHOP_HOST_RE = Regex(
        "(?i)(?<![a-z0-9-])(" + SHOP_HOSTS.joinToString("|") { Regex.escape(it) } + ")(?![a-z0-9-])",
    )

    /** 淘口令类符号串：￥AbCd1234￥ / (￥AbCd1234￥) / €...€ 等。 */
    private val CODE_RE = Regex(
        "[￥¥€£¢₴₤₳₵₱₩₪₫฿][A-Za-z0-9]{4,}[￥¥€£¢₴₤₳₵₱₩₪₫฿]",
    )

    /** 美团/饿了么/拼多多「下蛋」口令：`长按copy本段话下蛋2(p6nH6lYBbTk):// CA1371`。 */
    private val EGG_CODE_RE = Regex(
        "(?i)(copy\\s*本段话|下蛋|长按copy).{0,20}\\([A-Za-z0-9]{6,}\\)\\s*://",
    )

    /** 明确的推广短语：命中任意一条即过滤。 */
    private val STRONG_PHRASES = listOf(
        "淘口令", "复制口令", "复制这条信息", "复制本条信息", "复制整段信息", "复制这段文字",
        "打开淘宝", "打开手机淘宝", "打开天猫", "打开京东", "打开拼多多", "打开美团", "打开饿了么",
        "外卖券", "外卖红包", "外卖神券", "外卖优惠券", "外卖满减",
        "美团红包", "美团神券", "美团优惠券", "饿了么红包", "饿了么神券", "饿了么优惠券",
        "神券", "大额券", "满减券", "无门槛券", "领券", "领红包", "天天领红包",
        "返利", "返现", "0元购", "1元购", "一分购", "1分购", "百亿补贴", "限时秒杀",
        "下单立减", "隐藏优惠券", "购物链接", "商品链接", "购买链接", "下单链接", "带货链接",
        "点击链接购买", "点击链接领取", "券后价", "口令红包", "淘宝口令", "京东口令", "拼多多口令",
        "美团口令", "饿了么口令",
        // 2026-12-17 真机关注页补充：清仓/特价/先拍先发类带货文案（无链接无口令）
        "清仓甩卖", "清仓特价", "清仓处理", "清仓大甩卖", "换季清仓", "断码清仓", "亏本清仓", "亏本甩卖",
        "先拍先发", "拍下立减", "拍下改价", "拍一发", "买一送一", "买二送一", "第二件半价",
        "限时特价", "今日特价", "白菜价", "捡漏价", "工厂直销", "厂家直销", "源头工厂",
        "一件代发", "现货秒发", "手慢无", "券后", "全网最低价", "福利价",
        "复制链接",
        // 2026-12-17 真机关注页补充：美团/饿了么/拼多多「下蛋」口令文案
        "copy本段话", "长按copy", "本段话", "复制本段话",
        // 2026-12-18 真机关注页补充：服装清仓带货文章（「开始断码了！李宁棉服神车现货…」）
        "断码了", "断码清仓", "免费退换", "现货速发", "超多回购", "特价200单",
        "纯捡漏", "有货的话就先拍", "先拍先发", "神车现货", "棉服神车",
    )

    /** 需要「推广场景词 + 动作/权益词」同时出现才算命中，避免误杀普通动态。 */
    private val COMBO_RULES: List<Pair<List<String>, List<String>>> = listOf(
        listOf("外卖") to listOf("券", "红包", "优惠", "满减", "神券", "折扣", "补贴", "领券", "领取"),
        listOf("美团", "饿了么") to listOf("券", "红包", "优惠", "满减", "神券", "折扣", "领券", "领取"),
        listOf("淘宝", "天猫", "京东", "拼多多") to listOf("链接", "券", "红包", "优惠", "口令", "下单", "购买"),
        listOf("购物", "商品") to listOf("链接", "券", "优惠", "红包", "下单", "购买", "折扣"),
        listOf("优惠券", "红包") to listOf("领", "点击", "链接", "复制", "打开", "抢", "下单", "购买", "免费"),
        listOf("复制") to listOf("口令", "链接打开", "打开淘宝", "打开京东", "打开拼多多", "打开美团", "打开饿了么"),
        listOf("点击") to listOf("链接", "购买", "下单", "领取"),
        listOf("口令") to listOf("复制", "打开", "红包", "淘"),
        listOf("http://", "https://", "www.") to listOf("券", "优惠", "下单", "购买", "购物", "红包", "秒杀", "折扣", "特价", "领券"),
        // 2026-12-17 真机关注页补充：
        // 「奥特莱斯清仓！！降价了！！109抢李宁棉服，特价200单！！…先拍先发货」
        listOf(
            "清仓", "特价", "降价", "折扣", "甩卖", "特卖", "促销", "白菜价", "捡漏",
            "断码", "换季", "清库存", "亏本", "抢购",
        ) to listOf(
            "抢", "拍", "下单", "购买", "发货", "库存", "包邮", "限时",
            "款式", "尺码", "码数", "链接", "券", "优惠", "折", "工厂", "厂家", "直销",
            "特价", "清仓", "甩卖", "秒杀",
        ),
        listOf("奥特莱斯", "奥莱") to listOf(
            "清仓", "特价", "降价", "折扣", "抢", "拍", "发货", "单", "款式", "包邮", "元", "促销",
        ),
        listOf("包邮") to listOf(
            "元", "抢", "拍", "下单", "发货", "清仓", "特价", "链接", "点击", "领券", "件", "单", "起",
        ),
        listOf("拍") to listOf("发货", "立减", "改价", "一件", "两件", "秒发"),
        listOf("库存") to listOf("清仓", "特价", "有限", "不多", "抢", "拍", "下单", "秒"),
        listOf("尺码", "码数") to listOf("齐全", "款式", "拍", "下单", "清仓", "特价"),
    )

    /**
     * 命中原因（日志用）；未命中返回 null。
     * 返回值形如 `shop_host` / `code` / `phrase:清仓甩卖` / `combo:清仓+抢`。
     */
    fun matchReason(text: String?): String? {
        if (text.isNullOrBlank()) return null
        // 异体字归一：外卖劵 → 外卖券
        val t = text.replace('劵', '券')
        if (SHOP_HOST_RE.containsMatchIn(t)) return "shop_host"
        if (CODE_RE.containsMatchIn(t)) return "code"
        if (EGG_CODE_RE.containsMatchIn(t)) return "egg_code"
        STRONG_PHRASES.firstOrNull { t.contains(it) }?.let { return "phrase:$it" }
        for ((a, b) in COMBO_RULES) {
            val hitA = a.firstOrNull { t.contains(it) } ?: continue
            val hitB = b.firstOrNull { it != hitA && t.contains(it) } ?: continue
            return "combo:$hitA+$hitB"
        }
        return null
    }

    /** 文本是否属于购物推广动态。 */
    fun shouldFilter(text: String?): Boolean = matchReason(text) != null
}
