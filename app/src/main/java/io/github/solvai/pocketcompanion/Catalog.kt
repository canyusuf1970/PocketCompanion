package io.github.solvai.pocketcompanion

/** A free stock avatar published by duix.com. Previews are in assets/avatars. */
data class AvatarOption(val id: String, val name: String, val url: String, val sizeMb: Int)

/** A Supertonic voice style for Turkish speech. */
data class VoiceOption(val id: String, val name: String, val language: String, val speakerId: Int)

object Catalog {
    val avatars = listOf(
        AvatarOption("yiyao", "Yi Yao", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194263441/yiyao_20240418.zip", 271),
        AvatarOption("sophie", "Sophie", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719193425133/sufei_20240409.zip", 45),
        AvatarOption("murongxiao", "Mu Rong Xiao", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719193516102/murongxiao_20240410.zip", 397),
        AvatarOption("coldflame", "Cold Flame", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719193451931/lengyan_20240407.zip", 149),
        AvatarOption("amelia", "Amelia", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719193625986/amelia_20240411.zip", 408),
        AvatarOption("zhaoya", "Zhao Ya", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194234727/zhaoya_20240411.zip", 111),
        AvatarOption("xinyan", "Xin Yan", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194373660/xinyan_20240411.zip", 401),
        AvatarOption("xiaoxuan", "Xiao Xuan", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194313414/xiaoxuan_20240418.zip", 356),
        AvatarOption("siyao", "Si Yao", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194450521/siyao_20240418.zip", 410),
        AvatarOption("shiya", "Shi Ya", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194516880/shiya_20240409.zip", 61),
        AvatarOption("dearsister", "Dear Sister", "https://digital-public.obs.cn-east-3.myhuaweicloud.com/duix/digital/model/1719194007931/bendi1_0329.zip", 58),
    )

    val voices = listOf(
        VoiceOption("f1", "Kadın 1", "Türkçe · Kadın", 0),
        VoiceOption("f2", "Kadın 2", "Türkçe · Kadın", 1),
        VoiceOption("f3", "Kadın 3", "Türkçe · Kadın", 2),
        VoiceOption("f4", "Kadın 4", "Türkçe · Kadın", 3),
        VoiceOption("f5", "Kadın 5", "Türkçe · Kadın", 4),
        VoiceOption("m1", "Erkek 1", "Türkçe · Erkek", 5),
        VoiceOption("m2", "Erkek 2", "Türkçe · Erkek", 6),
        VoiceOption("m3", "Erkek 3", "Türkçe · Erkek", 7),
        VoiceOption("m4", "Erkek 4", "Türkçe · Erkek", 8),
        VoiceOption("m5", "Erkek 5", "Türkçe · Erkek", 9),
    )

    fun avatar(id: String?): AvatarOption = avatars.firstOrNull { it.id == id } ?: avatars.first()

    fun voice(id: String?): VoiceOption = voices.firstOrNull { it.id == id } ?: voices.first()
}
