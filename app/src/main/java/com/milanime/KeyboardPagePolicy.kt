package com.milanime

/**
 * 键盘页面可见性策略（纯 Kotlin，JVM 单测可覆盖）。
 *
 * 动作键（发送/搜索/前往/完成/换行）只存在于字母主键盘底行；九宫格数字页和符号页的底行
 * 没有动作键槽位。动作键虽然不参与这两页的触摸命中，但在玻璃模式下由 actionKeys 单独动态
 * 补画，必须按当前页显式隐藏，否则它残留的旧矩形会叠在数字/符号键上（例如数字页右下角
 * 出现“发送”覆盖退格键）。
 */
object KeyboardPagePolicy {
    const val PAGE_LETTERS = 0
    const val PAGE_NUM = 1
    const val PAGE_SYMBOL = 2

    fun showsActionKey(page: Int): Boolean = page == PAGE_LETTERS
}
