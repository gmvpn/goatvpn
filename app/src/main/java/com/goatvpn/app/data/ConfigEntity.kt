package com.goatvpn.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

@Entity(tableName = "configs")
data class ConfigEntity(

    @PrimaryKey
    val id: String,

    val config: String,

    val protocol: String,

    // آخرین اطلاعات تست Local
    val probeLatencyMs: Long? = null,

    val downloadSpeedKbps: Double? = null,

    val testDurationMs: Long? = null,

    // وضعیت مستقل پشتیبانی IPv6
    // مقادیر مجاز:
    // UNKNOWN / SUPPORTED / UNSUPPORTED / INCONCLUSIVE
    @ColumnInfo(defaultValue = "'UNKNOWN'")
    val ipv6SupportStatus: String = "UNKNOWN",

    // تأخیر آخرین تست موفق IPv6
    val ipv6ProbeLatencyMs: Long? = null,

    // زمان آخرین تلاش برای تست IPv6
    val lastIpv6TestAt: Long? = null,

    // رتبه اصلی دریافتی از Backend؛ برای Bootstrap اولیه حفظ می‌شود.
    // null یعنی کانفیگ هنوز از Backend رتبه‌ای دریافت نکرده است.
    val backendRank: Int? = null,

    // نتیجه و زمان آخرین تست PASS ثبت‌شده در Backend؛ فقط برای اولین Bootstrap.
    val backendTestStatus: String? = null,
    val backendLastTestedAt: Long? = null,

    // تعداد شکست‌های متوالی تست Local؛ در حذف مبتنی بر General دخالت ندارد.
    // فقط FAIL این شمارنده را افزایش می‌دهد؛ PASS و SLOW آن را صفر می‌کنند.
    // INCONCLUSIVE تغییری در آن ایجاد نمی‌کند.
    val consecutiveFailures: Int = 0,

    // فیلد قدیمی برای سازگاری با دیتابیس
    // دیگر مبنای حذف کانفیگ نیست.
    val consecutiveGeneralInconclusive: Int = 0,

    // زمان آخرین تست Local
    val lastTestedAt: Long? = null,

    // زمان آخرین تلاش برای تست General
    val lastGeneralTestAt: Long? = null,

    // وضعیت آخرین تلاش برای تست General
    // مقادیر مجاز: PASS / SLOW / FAIL / INCONCLUSIVE
    val lastGeneralTestStatus: String? = null,

    // آخرین اطلاعات معتبر تست General
    // نتیجه INCONCLUSIVE نباید این اطلاعات را تغییر دهد.
    val lastGeneralPingMs: Long? = null,

    val lastGeneralDownloadSpeedKbps: Double? = null,

    val lastGeneralTestDurationMs: Long? = null,

    // زمان آخرین نتیجه معتبر General
    val lastGeneralValidAt: Long? = null,

    // آخرین نتیجه معتبر General؛ FAIL و INCONCLUSIVE مقدار قبلی را overwrite نمی‌کنند.
    // مقادیر معتبر: PASS / SLOW
    val lastGeneralValidStatus: String? = null,

    // وضعیت آخرین تست Local
    // مقادیر مجاز: PASS / SLOW / FAIL
    // INCONCLUSIVE وضعیت معتبر قبلی را بازنویسی نمی‌کند.
    val lastOverallTestStatus: String? = null,

    // نتیجه آخرین تست Local
    // PASS و SLOW برابر true، و FAIL برابر false هستند.
    val lastTestPassed: Boolean? = null,

    // Deprecated legacy column kept only to preserve existing Room databases.
    // Bootstrap no longer reads or writes this field; Active/Reserve are
    // stored exclusively in bootstrap_state.
    @ColumnInfo(defaultValue = "0")
    val isStandby: Boolean = false,

    val addedAt: Long = System.currentTimeMillis(),

    // Consecutive failures from General/public tests only.
    // Local diagnostics have their own legacy consecutiveFailures counter.
    @ColumnInfo(defaultValue = "0")
    val consecutiveGeneralFailures: Int = 0,

    // Consecutive General test measurements below 125 KB/s.
    // Any recorded result without a below-threshold speed resets this streak.
    @ColumnInfo(defaultValue = "0")
    val consecutiveGeneralSlow: Int = 0
)
