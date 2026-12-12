package com.phantomvoice.app.data

enum class VoiceCategory(val label: String) {
    ALL("全部"),
    CUSTOM("自定义"),
    ZH_FEMALE("中文女声"),
    ZH_MALE("中文男声"),
    DIALECT("趣味方言"),
    ENGLISH("英语外语"),
}

data class VoicePreset(
    val id: String,
    val name: String,
    val tag: String,
    val scene: String = "通用场景",
    val isFemale: Boolean = tag.startsWith("女声"),
    val isDialect: Boolean = false,
    val isEnglish: Boolean = false,
)

/**
 * 火山引擎豆包语音合成 3.0（Seed TTS 3.0 / *_v3_uranus_bigtts）完整官方音色库（共 69 款）：
 * 全系原生支持跨语种与 80+ 行内情感控制标签（如 [轻笑]、[叹气]、[耳语]）。
 */
object DoubaoVoicePresets {
    const val DEFAULT_V3_SPEAKER_ID = "multi_female_tuanzi_v3_uranus_bigtts"

    val all: List<VoicePreset> = listOf(
        VoicePreset("multi_female_tuanzi_v3_uranus_bigtts", "团子", "女声·通用", "通用场景", true, false, false),
        VoicePreset("multi_male_taocheng_v3_uranus_bigtts", "小天", "男声·通用", "通用场景", false, false, false),
        VoicePreset("multi_male_m191_v3_uranus_bigtts", "云舟", "男声·通用", "通用场景", false, false, false),
        VoicePreset("multi_female_zhixingnv_v3_uranus_bigtts", "知性女声", "女声·通用", "通用场景", true, false, false),
        VoicePreset("multi_female_xinlingjitang_v3_uranus_bigtts", "心灵鸡汤", "女声·通用", "通用场景", true, false, false),
        VoicePreset("multi_female_wenrouxiaoya_v3_uranus_bigtts", "温柔小雅", "女声·通用", "通用场景", true, false, false),
        VoicePreset("multi_male_youyoujunzi_v3_uranus_bigtts", "悠悠君子", "男声·通用", "通用场景", false, false, false),
        VoicePreset("multi_female_wenroushunv_v3_uranus_bigtts", "温柔淑女", "女声·通用", "通用场景", true, false, false),
        VoicePreset("multi_male_yangguangqingnian_v3_uranus_bigtts", "阳光青年", "男声·通用", "通用场景", false, false, false),
        VoicePreset("multi_female_kefunvsheng_v3_uranus_bigtts", "暖阳女声", "女声·客服", "客服场景", true, false, false),
        VoicePreset("multi_female_huoliyingxiao_nv_v3_uranus_bigtts", "活力小满", "女声·客服", "客服场景", true, false, false),
        VoicePreset("multi_female_wenroucuishou_lingling_v3_uranus_bigtts", "外呼凌凌", "女声·客服", "客服场景", true, false, false),
        VoicePreset("multi_female_jietingkefu_wanjun_v3_uranus_bigtts", "客服婉君", "女声·客服", "客服场景", true, false, false),
        VoicePreset("multi_female_yingxiaokefu_xiaonan_v3_uranus_bigtts", "营销小楠", "女声·客服", "客服场景", true, false, false),
        VoicePreset("multi_female_yingyujiaoxue_v3_uranus_bigtts", "Tina老师", "女声·双语", "教育场景", true, false, false),
        VoicePreset("multi_female_xiaoxue_v3_uranus_bigtts", "儿童绘本", "女声·有声", "有声阅读", true, false, false),
        VoicePreset("multi_male_xuanyijieshuo_v3_uranus_bigtts", "悬疑解说", "男声·有声", "有声阅读", false, false, false),
        VoicePreset("multi_female_shaoergushi_v3_uranus_bigtts", "少儿故事", "女声·有声", "有声阅读", true, false, false),
        VoicePreset("multi_male_shenyeboke_v3_uranus_bigtts", "深夜播客", "男声·有声", "有声阅读", false, false, false),
        VoicePreset("multi_male_qingcang_v3_uranus_bigtts", "擎苍", "男声·有声", "有声阅读", false, false, false),
        VoicePreset("multi_female_tvbnv_v3_uranus_bigtts", "TVB女声", "女声·配音", "视频配音", true, false, false),
        VoicePreset("multi_male_yizhipiannan_v3_uranus_bigtts", "译制片男", "男声·配音", "视频配音", false, false, false),
        VoicePreset("multi_female_qiaopinv_v3_uranus_bigtts", "俏皮女声", "女声·配音", "视频配音", true, false, false),
        VoicePreset("multi_male_sunwukong_v3_uranus_bigtts", "猴哥", "男声·配音", "视频配音", false, false, false),
        VoicePreset("multi_female_peiqi_v3_uranus_bigtts", "佩奇猪", "女声·配音", "视频配音", true, false, false),
        VoicePreset("multi_male_ruyayichen_v3_uranus_bigtts", "儒雅逸辰", "男声·配音", "视频配音", false, false, false),
        VoicePreset("multi_female_mizai_v3_uranus_bigtts", "黑猫侦探社咪仔", "女声·配音", "视频配音", true, false, false),
        VoicePreset("multi_male_liangsangmengzai_v3_uranus_bigtts", "亮嗓萌仔", "男声·配音", "视频配音", false, false, false),
        VoicePreset("multi_female_liuchangnv_v3_uranus_bigtts", "流畅女声", "女声·配音", "视频配音", true, false, false),
        VoicePreset("multi_male_lanyinmianbao_v3_uranus_bigtts", "懒音绵宝", "男声·配音", "视频配音", false, false, false),
        VoicePreset("multi_female_chunribu_v3_uranus_bigtts", "春日部姐姐", "女声·陪聊", "角色扮演", true, false, false),
        VoicePreset("multi_female_xiaohe_taiwan_v3_uranus_bigtts", "小何", "女声·陪聊", "角色扮演", true, false, false),
        VoicePreset("multi_male_kailangdidi_v3_uranus_bigtts", "开朗弟弟", "男声·陪聊", "角色扮演", false, false, false),
        VoicePreset("multi_female_changshadialectfemalevoicedb_1_v3_uranus_bigtts", "长沙小湘", "女声·长沙话", "趣味方言", true, true, false),
        VoicePreset("multi_male_cantonesemalevoicedb_3_v3_uranus_bigtts", "粤语小滨", "男声·粤语", "趣味方言", false, true, false),
        VoicePreset("multi_female_henandialectfemalevoicedb_1_v3_uranus_bigtts", "豫州小妮", "女声·河南话", "趣味方言", true, true, false),
        VoicePreset("multi_female_sichuandialectfemalevoicedb_3_v3_uranus_bigtts", "安逸川妹", "女声·四川话", "趣味方言", true, true, false),
        VoicePreset("multi_female_cantonesefemalevoicedb_4_v3_uranus_bigtts", "粤语小洁", "女声·粤语", "趣味方言", true, true, false),
        VoicePreset("multi_male_jamie_v3_uranus_bigtts", "Jamie", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_female_sarah_v3_uranus_bigtts", "Sarah", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_wenrouzhishijieshuonv_v3_uranus_bigtts", "Megan", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_scarlet_p1_v3_uranus_bigtts", "Scarlet", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_lana_del_rey_parky_s_p1_v3_uranus_bigtts", "Ivy", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_jenny_v3_uranus_bigtts", "Jenny", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_zendaya_p1_v3_uranus_bigtts", "Zendaya", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_myra_cmb_v3_uranus_bigtts", "Sunny", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_myra_v3_uranus_bigtts", "Myra", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_male_michael_kevin_v3_uranus_bigtts", "Michael_Kevin", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_michael_v3_uranus_bigtts", "Hank", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_female_mel_v3_uranus_bigtts", "Mel", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_male_kevin_v3_uranus_bigtts", "Kevin", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_josh_coery_v3_uranus_bigtts", "Josiah", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_m208_v3_uranus_bigtts", "Levi", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_audiobooknick_v3_uranus_bigtts", "Peter", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_mpho_v3_uranus_bigtts", "Owen", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_benukaudiobook_v3_uranus_bigtts", "Tobias", "男声·英音", "英语外语", false, false, true),
        VoicePreset("multi_male_marcus_v3_uranus_bigtts", "Marcus", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_tim_v3_uranus_bigtts", "Tim", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_female_stokie_v3_uranus_bigtts", "Stokie", "女声·英音", "英语外语", true, false, true),
        VoicePreset("multi_female_lisa_v3_uranus_bigtts", "Lisa", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_lisaamused_v3_uranus_bigtts", "Grace", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_dacey_v3_uranus_bigtts", "Dacey", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_male_emompho_v3_uranus_bigtts", "Mpho", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_female_emosarah_v3_uranus_bigtts", "Naomi", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_female_sharron_v3_uranus_bigtts", "Sharron", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_male_motivational-coach_v3_uranus_bigtts", "Rory", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_female_rachel_p1_v3_uranus_bigtts", "Rachel", "女声·美音", "英语外语", true, false, true),
        VoicePreset("multi_male_michael-mouse_v3_uranus_bigtts", "Chip", "男声·美音", "英语外语", false, false, true),
        VoicePreset("multi_male_joker_v3_uranus_bigtts", "Joker", "男声·美音", "英语外语", false, false, true),
    )

    fun isV3Clone(resourceId: String): Boolean =
        resourceId.trim() == DoubaoEndpointConfig.TTS_3_0_CLONE_RESOURCE_ID

    fun isSupportedSpeaker(
        speakerId: String,
        customVoices: List<CustomVoicePreset> = emptyList(),
    ): Boolean {
        val trimmed = speakerId.trim()
        if (trimmed.isEmpty()) return false
        if (customVoices.any { it.id.trim() == trimmed }) return true
        if (all.any { it.id == trimmed }) return true
        return trimmed.contains("_v3_")
    }

    fun toVoicePreset(custom: CustomVoicePreset): VoicePreset = VoicePreset(
        id = custom.id.trim(),
        name = custom.name.trim().ifEmpty { custom.id.trim() },
        tag = "自定义·${resourceIdLabel(custom.resourceId)}",
        scene = "自定义",
        isFemale = false,
    )

    fun resourceIdLabel(resourceId: String): String = when (resourceId.trim()) {
        DoubaoEndpointConfig.TTS_3_0_CLONE_RESOURCE_ID -> "3.0 复刻"
        else -> "3.0 标准"
    }

    fun filter(
        category: VoiceCategory,
        query: String = "",
        customVoices: List<CustomVoicePreset> = emptyList(),
    ): List<VoicePreset> {
        val customPresets = customVoices.map(::toVoicePreset)
        val q = query.trim().lowercase()
        val base = if (q.isNotEmpty() && category != VoiceCategory.CUSTOM) {
            customPresets + all
        } else {
            when (category) {
                VoiceCategory.ALL -> customPresets + all
                VoiceCategory.CUSTOM -> customPresets
                VoiceCategory.ZH_FEMALE -> all.filter { !it.isDialect && !it.isEnglish && it.isFemale }
                VoiceCategory.ZH_MALE -> all.filter { !it.isDialect && !it.isEnglish && !it.isFemale }
                VoiceCategory.DIALECT -> all.filter { it.isDialect }
                VoiceCategory.ENGLISH -> all.filter { it.isEnglish }
            }
        }
        if (q.isEmpty()) return base
        return base.filter { preset ->
            preset.name.lowercase().contains(q) ||
                preset.tag.lowercase().contains(q) ||
                preset.scene.lowercase().contains(q) ||
                preset.id.lowercase().contains(q)
        }
    }

    fun countFor(
        category: VoiceCategory,
        customVoices: List<CustomVoicePreset> = emptyList(),
    ): Int = filter(category, "", customVoices).size

    fun displayName(
        speakerId: String,
        customVoices: List<CustomVoicePreset> = emptyList(),
    ): String {
        val trimmed = speakerId.trim()
        customVoices.firstOrNull { it.id.trim() == trimmed }?.let {
            return it.name.trim().ifEmpty { trimmed }
        }
        return all.firstOrNull { it.id == trimmed }?.name ?: trimmed.ifEmpty { "未选择" }
    }

    fun displayTag(
        speakerId: String,
        customVoices: List<CustomVoicePreset> = emptyList(),
    ): String {
        val trimmed = speakerId.trim()
        customVoices.firstOrNull { it.id.trim() == trimmed }?.let {
            return "自定义 · ${resourceIdLabel(it.resourceId)}"
        }
        return all.firstOrNull { it.id == trimmed }?.tag ?: "3.0 自定义"
    }
}
