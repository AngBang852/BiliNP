package com.bilipnp.app.feature.sponsor

import android.view.View

/** 宿主 View 的资源 id 名（拿不到返回空串）。2026-12-31 从 SponsorUi 的成员扩展提成包级，拆分后共用。 */
internal fun View.resourceName(): String = runCatching {
    if (id == View.NO_ID) "" else resources.getResourceEntryName(id)
}.getOrDefault("")
