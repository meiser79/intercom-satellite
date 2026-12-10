package me.meiser79.intercomsatellite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabTemplate
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * Intercom Satellite in Android Auto: the kiosks and the app's call list, to call with a tap.
 * Android Auto shows the calls themselves, which go to Telecom (TelecomCalls), with its own call
 * screen.
 */
class IntercomCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        HostValidator.Builder(this)
            .addAllowedHosts(R.array.car_hosts)
            .build()

    override fun onCreateSession(): Session =
        object : Session() {
            private lateinit var home: HomeScreen

            override fun onCreateScreen(intent: Intent): Screen {
                home = HomeScreen(carContext)
                opened(intent)
                return home
            }

            override fun onNewIntent(intent: Intent) {
                opened(intent)
            }

            /** From the missed-call notice: the call list, or calling the kiosk back. */
            private fun opened(intent: Intent) {
                if (intent.hasExtra(EXTRA_CALLS)) home.showCalls()
                intent.getStringExtra(EXTRA_CALL_BACK)?.let { startCall(carContext, it) }
            }
        }

    companion object {
        const val EXTRA_CALLS = "calls"
        const val EXTRA_CALL_BACK = "callBack"
    }
}

/** Calls a kiosk from the car, or says why not. */
private fun startCall(context: CarContext, peerId: String) {
    val service = IntercomService.instance
    val e = service?.engine ?: return
    // The kiosks are kept by address; the call list knows them by ID.
    val p = e.peers.values.firstOrNull { it.id == peerId }
    when {
        e.active() -> toast(context, context.getString(R.string.toast_finish_call_first))
        p == null || !p.ready ->
            toast(context, context.getString(R.string.toast_peer_unreachable))
        // Only the app on the phone can ask for the microphone.
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED ->
            toast(context, context.getString(R.string.car_no_microphone))
        else -> {
            service.microphone()
            e.call(p, false)
            toast(context, context.getString(R.string.car_calling, e.config.display(p)))
        }
    }
}

private fun toast(context: CarContext, text: String) {
    CarToast.makeText(context, text, CarToast.LENGTH_SHORT).show()
}

/** What the car screens show, kept current while one shows. */
private abstract class CarScreen(context: CarContext) : Screen(context), DefaultLifecycleObserver {
    private val handler = Handler(Looper.getMainLooper())
    private val refresh =
        object : Runnable {
            override fun run() {
                invalidate()
                handler.postDelayed(this, REFRESH_MS)
            }
        }

    init {
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        handler.postDelayed(refresh, REFRESH_MS)
    }

    override fun onStop(owner: LifecycleOwner) {
        handler.removeCallbacks(refresh)
    }

    protected val engine: Engine?
        get() = IntercomService.instance?.engine

    protected fun icon(drawable: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, drawable))
            .setTint(CarColor.DEFAULT)
            .build()

    /** How many rows a list may have in this car. */
    private val rowLimit: Int
        get() =
            if (carContext.carAppApiLevel >= 2)
                carContext
                    .getCarService(ConstraintManager::class.java)
                    .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
            else 6

    /**
     * "Do not disturb" to switch, then the kiosks, favorites first, each with its room's icon and,
     * when it cannot take a call, why.
     */
    protected fun kiosks(list: ListTemplate.Builder) {
        val e = engine
        if (e == null) {
            list.setSingleList(empty(R.string.car_off))
            return
        }
        val favorites = ItemList.Builder()
        val others = ItemList.Builder()
        val dnd =
            Row.Builder()
                .setTitle(carContext.getString(R.string.dnd_title))
                .setImage(icon(R.drawable.ic_do_not_disturb), Row.IMAGE_TYPE_ICON)
                .setToggle(
                    Toggle.Builder { on ->
                            e.config.setDnd(on)
                            e.changed()
                            DndTileService.refresh(carContext)
                        }
                        .setChecked(e.config.dnd())
                        .build()
                )
                .build()
        var favoriteCount = 0
        var count = 0
        for (p in Peers.sorted(e, e.config)) {
            // One row goes to "do not disturb".
            if (count + 1 >= rowLimit) break
            count++
            val row =
                Row.Builder()
                    .setTitle(e.config.display(p))
                    .setImage(icon(RoomIcons.drawable(e.config.icon(p.id))), Row.IMAGE_TYPE_ICON)
                    .setOnClickListener { startCall(carContext, p.id) }
            if (!p.ready) row.addText(carContext.getString(p.status.label))
            if (e.config.favorite(p.id)) {
                favorites.addItem(row.build())
                favoriteCount++
            } else others.addItem(row.build())
        }
        // Sections need rows: without kiosks, one says so.
        if (count == 0)
            others.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_no_kiosks)).build())
        list.addSectionedList(
            SectionedItemList.create(
                ItemList.Builder().addItem(dnd).build(),
                carContext.getString(R.string.app_name),
            )
        )
        if (favoriteCount > 0)
            list.addSectionedList(
                SectionedItemList.create(
                    favorites.build(),
                    carContext.getString(R.string.car_favorites),
                )
            )
        if (count == 0 || count > favoriteCount)
            list.addSectionedList(
                SectionedItemList.create(
                    others.build(),
                    carContext.getString(R.string.kiosks_title),
                )
            )
    }

    /** The app's own call list, newest first; a tap calls the kiosk back. */
    protected fun history(list: ListTemplate.Builder) {
        val e = engine
        if (e == null) {
            list.setSingleList(empty(R.string.car_off))
            return
        }
        val items = ItemList.Builder()
        items.setNoItemsMessage(carContext.getString(R.string.history_empty_title))
        val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        for (item in CallHistory(e.config.prefs).entries().take(rowLimit))
            items.addItem(historyRow(e, item, dates))
        list.setSingleList(items.build())
    }

    private fun historyRow(e: Engine, item: JSONObject, dates: DateFormat): Row {
        val id = item.optString("id")
        val announcement = item.optBoolean("announcement")
        val alias = e.config.alias(id)
        val name =
            when {
                announcement ->
                    carContext.getString(
                        R.string.history_announcement,
                        item.optString("name", carContext.getString(R.string.history_kiosks)),
                    )
                alias.isNotEmpty() -> alias
                else -> item.optString("name", carContext.getString(R.string.fallback_kiosk))
            }
        val seconds = item.optLong("seconds")
        var result = item.optString("result")
        if (seconds > 0)
            result += "  ·  " + String.format(Locale.ROOT, "%d:%02d min", seconds / 60, seconds % 60)
        val row =
            Row.Builder()
                .setTitle(name)
                .addText(dates.format(Date(item.optLong("at"))))
                .addText(result)
                .setImage(
                    icon(
                        when {
                            announcement -> R.drawable.ic_volume_up
                            item.optBoolean("out") -> R.drawable.ic_north_east
                            else -> R.drawable.ic_south_west
                        }
                    ),
                    Row.IMAGE_TYPE_ICON,
                )
        if (id.isNotEmpty() && !announcement) row.setOnClickListener { startCall(carContext, id) }
        return row.build()
    }

    private fun empty(message: Int): ItemList =
        ItemList.Builder().setNoItemsMessage(carContext.getString(message)).build()

    private companion object {
        /** How often the lists follow kiosks coming and going and calls ending. */
        const val REFRESH_MS = 5_000L
    }
}

/** Kiosks and calls as two tabs; a car before tabs has the calls one screen further. */
private class HomeScreen(context: CarContext) : CarScreen(context) {
    private var tab = KIOSKS

    /** Opens the call list, as for a missed call. */
    fun showCalls() {
        tab = CALLS
        if (carContext.carAppApiLevel < 6) screenManager.push(HistoryScreen(carContext))
        else invalidate()
    }

    override fun onGetTemplate(): Template {
        if (carContext.carAppApiLevel < 6) {
            val list = ListTemplate.Builder()
            kiosks(list)
            @Suppress("DEPRECATION") // the header needs car API 7
            return list
                .setTitle(carContext.getString(R.string.app_name))
                .setHeaderAction(Action.APP_ICON)
                .setActionStrip(
                    ActionStrip.Builder()
                        .addAction(
                            Action.Builder()
                                .setTitle(carContext.getString(R.string.history_title))
                                .setOnClickListener {
                                    screenManager.push(HistoryScreen(carContext))
                                }
                                .build()
                        )
                        .build()
                )
                .build()
        }
        val list = ListTemplate.Builder()
        if (tab == KIOSKS) kiosks(list) else history(list)
        return TabTemplate.Builder(
                object : TabTemplate.TabCallback {
                    override fun onTabSelected(tabContentId: String) {
                        tab = tabContentId
                        invalidate()
                    }
                }
            )
            .setHeaderAction(Action.APP_ICON)
            .addTab(tab(KIOSKS, R.string.kiosks_title, R.drawable.ic_call))
            .addTab(tab(CALLS, R.string.history_title, R.drawable.ic_history))
            .setTabContents(TabContents.Builder(list.build()).build())
            .setActiveTabContentId(tab)
            .build()
    }

    private fun tab(id: String, title: Int, drawable: Int): Tab =
        Tab.Builder()
            .setContentId(id)
            .setTitle(carContext.getString(title))
            .setIcon(icon(drawable))
            .build()

    private companion object {
        const val KIOSKS = "kiosks"
        const val CALLS = "calls"
    }
}

/** The call list on its own screen, for a car before tabs. */
private class HistoryScreen(context: CarContext) : CarScreen(context) {
    override fun onGetTemplate(): Template {
        val list = ListTemplate.Builder()
        history(list)
        @Suppress("DEPRECATION") // the header needs car API 7
        return list
            .setTitle(carContext.getString(R.string.history_title))
            .setHeaderAction(Action.BACK)
            .build()
    }
}
