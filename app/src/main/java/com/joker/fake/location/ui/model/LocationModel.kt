package com.joker.fake.location.ui.model

import java.io.Serializable
import java.util.concurrent.atomic.AtomicLong


/**
 * 保存的位置：id / 地址 / 经纬度
 *
 * @author Joker
 * @since 2025-07-12
 */
class LocationModel : Serializable {
    var id: Long = 0L
    var address: String? = null
    var latitude = 0.0
    var longitude = 0.0

    constructor(address: String?, latitude: Double, longitude: Double) {
        this.id = nextId()
        this.address = address
        this.latitude = latitude
        this.longitude = longitude
    }

    companion object {
        /**
         * id 生成器。
         * <p>
         * 原来直接写 {@code System.currentTimeMillis()}：同一毫秒内连续添加两条位置会撞 id，
         * 后果不只是显示问题 —— {@code DiffUtil.areItemsTheSame} 会把两条当成同一条，
         * 多选删除按 id 匹配也会一次删掉两条。
         * <p>
         * 这里把毫秒放大 1000 倍再自增：同一毫秒内最多 1000 个 id 不会重复，
         * 而且新值（约 1.7e15）永远大于历史版本存下的毫秒值（约 1.7e12），不会和旧数据冲突。
         */
        private val ID_SEQ = AtomicLong(System.currentTimeMillis() * 1000L)

        /**
         * 生成一个不与历史数据冲突的 id（Gson 反序列化时不会走到这里，id 从 JSON 读回）
         */
        @JvmStatic
        fun nextId(): Long = ID_SEQ.incrementAndGet()
    }
}
