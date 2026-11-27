package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 换源播放的**源清单管理**（2026-11-05）。
 *
 * 三层来源，按优先级合并去重：
 * 1. **内置**（编译进 APK，永远可用，见 [BUILTIN_JSON]）；
 * 2. **远程/用户**（`roam_unlock.sources_json`，可从 AnimeFlow 规则仓库或自己写）；
 * 3. 用户手动改的就是第 2 层，覆盖同名内置项。
 *
 * 不联网抓规则仓库 —— 这层只做「读配置 + 合并 + 校验」，联网交给调用方（菜单里的「更新源」按钮）。
 */
internal object UnlockSources {

    private const val TAG = "unlock.sources"

    /**
     * 内置源（示例形态，与 AnimeFlow `plugins/girigiri.json` 同一套 MacCMS 兼容接口）。
     *
     * 字段全用 `api=2` 的 API 模式：`get_list` 按标题搜、`get_detail` 按 id 取详情、
     * `vod_play_url` + `$$$`/`#`/`$` 三段分隔取集。
     */
    private const val BUILTIN_JSON = """
[
  {
    "api": "2",
    "version": "1.0.0",
    "name": "鲸鱼",
    "baseUrl": "https://jyzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://jyzyapi.com/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://jyzyapi.com/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "海豚",
    "baseUrl": "https://hhzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://hhzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://hhzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "乐子",
    "baseUrl": "https://cj.lziapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://cj.lziapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://cj.lziapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "1080",
    "baseUrl": "https://api.1080zyku.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.1080zyku.com/inc/apijson.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.1080zyku.com/inc/apijson.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "iqiyi",
    "baseUrl": "https://iqiyizy.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://iqiyizy.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://iqiyizy.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "360",
    "baseUrl": "https://360zy.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://360zy.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://360zy.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "西瓜",
    "baseUrl": "https://xgzy.tv/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://xgzy.tv/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://xgzy.tv/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "非凡",
    "baseUrl": "https://api.ffzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.ffzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.ffzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "光速",
    "baseUrl": "https://api.guangsuapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.guangsuapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.guangsuapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "红牛",
    "baseUrl": "https://www.hongniuzy2.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.hongniuzy2.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.hongniuzy2.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "虎牙",
    "baseUrl": "https://www.huyaapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.huyaapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.huyaapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "极速",
    "baseUrl": "https://jszyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://jszyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://jszyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "巨量",
    "baseUrl": "https://api.juliang.live/api/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.juliang.live/api/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.juliang.live/api/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "猫眼",
    "baseUrl": "https://api.maoyanapi.top/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.maoyanapi.top/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.maoyanapi.top/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "魔都",
    "baseUrl": "https://caiji.moduapi.cc/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://caiji.moduapi.cc/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://caiji.moduapi.cc/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "魔都2",
    "baseUrl": "https://www.mdzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.mdzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.mdzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "天堂",
    "baseUrl": "https://caiji.dyttzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://caiji.dyttzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://caiji.dyttzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "无忧",
    "baseUrl": "https://www.wyvod.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.wyvod.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://www.wyvod.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "无尽",
    "baseUrl": "https://api.wujinapi.me/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.wujinapi.me/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.wujinapi.me/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "新浪",
    "baseUrl": "https://api.xinlangapi.com/xinlangapi.php/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.xinlangapi.com/xinlangapi.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.xinlangapi.com/xinlangapi.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "ikun",
    "baseUrl": "https://ikunzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://ikunzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://ikunzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "U酷",
    "baseUrl": "https://api.ukuapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.ukuapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.ukuapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "优质",
    "baseUrl": "https://api.yzzy-api.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.yzzy-api.com/inc/apijson.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.yzzy-api.com/inc/apijson.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "天涯",
    "baseUrl": "https://tyyszy.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://tyyszy.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://tyyszy.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "量子2",
    "baseUrl": "https://cj.lzcaiji.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://cj.lzcaiji.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://cj.lzcaiji.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "CK",
    "baseUrl": "https://ckzy.me/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://ckzy.me/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://ckzy.me/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "索尼",
    "baseUrl": "https://suoniapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://suoniapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://suoniapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "最大2",
    "baseUrl": "https://zuidazy.me/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://zuidazy.me/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://zuidazy.me/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "暴风",
    "baseUrl": "https://bfzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://bfzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://bfzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "无尽2",
    "baseUrl": "https://api.wujinapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.wujinapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.wujinapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "速播",
    "baseUrl": "https://subocaiji.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://subocaiji.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://subocaiji.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "金鹰",
    "baseUrl": "https://jinyingzy.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://jinyingzy.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://jinyingzy.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.2.1",
    "name": "愛動漫",
    "baseUrl": "https://ani.girigirilove.com",
    "types": "anime",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://m3u8.girigirilove.com/api.php/Vod/get_list",
        "query": { "vod_name": "{keyword}", "offset": "0", "limit": "24" }
      },
      "listPath": "${'$'}.info.rows[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://m3u8.girigirilove.com/api.php/Vod/get_detail",
        "query": { "vod_id": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.info.vod_play_from",
      "roadEpisodesPath": "${'$'}.info.vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "最大3",
    "baseUrl": "https://api.zuidapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.zuidapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://api.zuidapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "无尽3",
    "baseUrl": "https://wjzyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://wjzyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://wjzyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "爱奇艺88",
    "baseUrl": "https://iqiyizyapi.com/",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://iqiyizyapi.com/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "https://iqiyizyapi.com/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "大猫",
    "baseUrl": "http://ddmf.net/",
    "types": "video",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "http://ddmf.net/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "http://ddmf.net/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  },
  {
    "api": "2",
    "version": "1.0.0",
    "name": "爱弹",
    "baseUrl": "http://lovedan.net/",
    "types": "video",
    "searchApiConfig": {
      "request": {
        "method": "GET",
        "url": "http://lovedan.net/api.php/provide/vod/",
        "query": { "ac": "list", "wd": "{keyword}" }
      },
      "listPath": "${'$'}.list[*]",
      "namePath": "${'$'}.vod_name",
      "sourcePath": "${'$'}.vod_id"
    },
    "chapterApiConfig": {
      "request": {
        "method": "GET",
        "url": "http://lovedan.net/api.php/provide/vod/",
        "query": { "ac": "detail", "ids": "{source}" }
      },
      "format": "delimited",
      "roadNamesPath": "${'$'}.list[0].vod_play_from",
      "roadEpisodesPath": "${'$'}.list[0].vod_play_url",
      "roadSeparator": "$$$",
      "episodeSeparator": "#",
      "fieldSeparator": "$"
    }
  }
]
"""


    /** 全部可用规则（内置 + 用户，按 name 去重，用户优先）。 */
    fun rules(): List<UnlockRule> {
        val builtin = UnlockRuleParser.parseList(BUILTIN_JSON)
        val user = UnlockRuleParser.parseList(Prefs.string(Prefs.K_UNLOCK_SOURCES))
        if (user.isEmpty()) return builtin.filter { it.usable }
        // ★ 2026-11-06「解析线路」子页：简化格式（`{"name":…,"base":…}`）是用户**看得见的整张表**，
        //   子页每次保存都把全表写回去，所以它必须整体替换内置表 —— 否则用户删掉的线路
        //   会因为内置层还在而继续被使用，界面上「删了」与实际上「还在用」自相矛盾。
        //   老的全量 JSON（带 searchApiConfig）保持原有的「内置 + 用户」增量语义不变。
        if (user.all { it.fromLine }) {
            val usable = user.filter { it.usable }
            if (usable.size < user.size) {
                Logger.d(TAG, "跳过 ${user.size - usable.size} 条不可用线路（名称或接口地址为空）")
            }
            return usable
        }
        val merged = LinkedHashMap<String, UnlockRule>()
        for (r in builtin) merged[r.name] = r
        for (r in user) merged[r.name] = r
        val usable = merged.values.filter { it.usable }
        if (usable.size < merged.size) {
            Logger.d(TAG, "跳过 ${merged.size - usable.size} 条不可用规则（要求 api>=2 且字段齐全）")
        }
        return usable
    }

    /** 用户层规则原文（菜单回显用）。 */
    fun userJson(): String = Prefs.string(Prefs.K_UNLOCK_SOURCES)

    /** 覆盖用户层规则；返回解析结果统计文案。 */
    fun saveUserJson(text: String): String {
        val raw = text.trim()
        if (raw.isEmpty()) {
            Prefs.putLocal(Prefs.K_UNLOCK_SOURCES, "")
            return "已清空自定义源，仅保留内置源"
        }
        val parsed = UnlockRuleParser.parseList(raw)
        if (parsed.isEmpty()) return "解析失败：不是合法的规则数组（参考 AnimeFlow plugins 目录里的 json）"
        val usable = parsed.count { it.usable }
        Prefs.putLocal(Prefs.K_UNLOCK_SOURCES, raw)
        return "已保存 ${parsed.size} 条规则，其中 $usable 条可用（api>=2 且字段齐全）"
    }


    // ---------------------------------------------------------------- 分类（2026-11-08）

    /**
     * 三条线路线路分类。用户口径：「影视」= 电影 + 电视剧（合并成一类），
     * 所以不是四个独立分类，而是「番剧 / 影视 / 综艺」三选。
     */
    const val TYPE_ANIME = "anime"
    const val TYPE_VIDEO = "video"
    const val TYPE_VARIETY = "variety"

    /** 分类 → 中文名。 */
    fun typeLabel(t: String): String = when (t.trim()) {
        TYPE_ANIME -> "番剧"
        TYPE_VIDEO -> "影视"
        TYPE_VARIETY -> "综艺"
        else -> ""
    }

    /** 规则支持的分类（空 = 全部）。 */
    fun typesOf(csv: String): String =
        csv.split(',').map { it.trim() }.filter { it in setOf(TYPE_ANIME, TYPE_VIDEO, TYPE_VARIETY) }
            .distinct().joinToString(",")

    /** 人类可读的分类标签：空 → 「全部」。 */
    fun typesLabel(csv: String): String {
        val list = typesOf(csv)
        if (list.isEmpty()) return "全部"
        return list.split(',').joinToString("+") { typeLabel(it) }
    }

    /** 这条规则是否适合当前内容类型（[want] 为 null 或规则未标注 → 一律算支持）。 */
    fun matchesType(ruleTypes: String, want: String?): Boolean {
        if (want.isNullOrBlank()) return true
        val list = typesOf(ruleTypes)
        if (list.isEmpty()) return true
        return list.split(',').any { it == want }
    }

    /** 按内容类型挑规则；`want = null` 时返回全部。 */
    fun rulesFor(want: String?): List<UnlockRule> = rules().filter { matchesType(it.types, want) }

    /** 「解析线路」子页用的清单（带分类）。 */
    fun lineListTyped(): List<Triple<String, String, String>> {
        val user = UnlockRuleParser.parseList(userJson())
        val src = if (user.isNotEmpty()) user else UnlockRuleParser.parseList(BUILTIN_JSON)
        return src.map { r -> Triple(r.name, r.search.url.ifBlank { r.baseUrl }, typesOf(r.types)) }
    }

    /** 覆盖带分类的线路清单。 */
    fun saveLineListTyped(items: List<Triple<String, String, String>>) {
        val arr = JSONArray()
        for ((rawName, rawBase, rawTypes) in items) {
            val name = rawName.trim()
            val base = rawBase.trim()
            if (name.isEmpty() && base.isEmpty()) continue
            arr.put(
                JSONObject().put("name", name).put("base", base).put("types", typesOf(rawTypes)),
            )
        }
        Prefs.putLocal(Prefs.K_UNLOCK_SOURCES, if (arr.length() == 0) "" else arr.toString())
    }


    /** 菜单摘要。 */
    fun summary(): String {
        val all = rules()
        if (all.isEmpty()) return "没有可用规则"
        val userCount = UnlockRuleParser.parseList(userJson()).size
        return "共 ${all.size} 个源" + if (userCount > 0) "（自定义 $userCount）" else "（全部内置）"
    }



    /** 自定义条数。 */
    fun userCount(): Int = UnlockRuleParser.parseList(userJson()).size

    // ---- 「解析线路」子页用的草稿区（新增线路时暂存两个输入框的值） ----------------
    //
    // 为什么不直接用两个 `Prefs` 键：草稿是**界面状态**，不该混进配置表（否则备份/导入
    // 会带上一条没保存的半成品）。放在内存里即可，页面重建时读回当前值。

    @Volatile
    private var draftName: String = ""

    @Volatile
    private var draftBase: String = ""

    /** 新增线路草稿的分类（2026-11-08）。 */
    @Volatile
    private var draftTypes: String = ""

    fun newDraftName(): String = draftName

    fun newDraftBase(): String = draftBase

    fun newDraftTypes(): String = draftTypes

    fun saveNewDraftName(v: String) {
        draftName = v
    }

    fun saveNewDraftBase(v: String) {
        draftBase = v
    }

    fun saveNewDraftTypes(v: String) {
        draftTypes = typesOf(v)
    }

    fun clearNewDraft() {
        draftName = ""
        draftBase = ""
        draftTypes = ""
    }


    /**
     * 记录最近一次命中的源（`url<TAB>referer<TAB>title`）。
     *
     * 内置播放器（WebView + hls.js）读它播放；这里不存任何令牌，只有源站地址本身。
     */
    fun saveLastHit(url: String, referer: String?, title: String) {
        Prefs.putLocal(Prefs.K_UNLOCK_LAST_HIT, listOf(url, referer.orEmpty(), title).joinToString("\t"))
    }


    fun saveLastResult(text: String) = Prefs.putLocal(Prefs.K_UNLOCK_LAST, text)
}
