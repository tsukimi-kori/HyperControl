package com.cinexaft.hypercontrol.hook.systemui.icon

import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.cinexaft.hypercontrol.base.Entry
import com.cinexaft.hypercontrol.base.SettingsHook
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

internal object IconReflect {
    const val TAG = "HyperControl.IconTuner"
    val mainHandler = Handler(Looper.getMainLooper())

    private val fieldCache = ConcurrentHashMap<String, Any>()
    private val missingField = Any()
    private val resIdCache = ConcurrentHashMap<String, Int>()

    /** Build a class name dynamically so R8 cannot rewrite bundled Kotlin/coroutines class names. */
    fun hostClassName(pkg: String, simple: String): String =
        StringBuilder(pkg.length + simple.length + 1).append(pkg).append('.').append(simple).toString()

    fun loadClass(loader: ClassLoader, name: String): Class<*>? =
        try {
            Class.forName(name, false, loader)
        } catch (_: Throwable) {
            null
        }

    fun findField(owner: Class<*>, name: String): Field? {
        val key = "${owner.name}#$name"
        fieldCache[key]?.let { return it as? Field }
        var cursor: Class<*>? = owner
        while (cursor != null && cursor != Any::class.java) {
            try {
                val field = cursor.getDeclaredField(name)
                field.isAccessible = true
                fieldCache[key] = field
                return field
            } catch (_: NoSuchFieldException) {
                cursor = cursor.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        fieldCache[key] = missingField
        return null
    }

    fun getField(target: Any, name: String): Any? =
        try {
            findField(target.javaClass, name)?.get(target)
        } catch (_: Throwable) {
            null
        }

    fun getIntField(target: Any, name: String, fallback: Int = 0): Int =
        try {
            findField(target.javaClass, name)?.getInt(target) ?: fallback
        } catch (_: Throwable) {
            fallback
        }

    fun getFloatField(target: Any, name: String, fallback: Float = 0f): Float =
        try {
            findField(target.javaClass, name)?.getFloat(target) ?: fallback
        } catch (_: Throwable) {
            fallback
        }

    fun getBooleanField(target: Any, name: String, fallback: Boolean = false): Boolean =
        try {
            findField(target.javaClass, name)?.getBoolean(target) ?: fallback
        } catch (_: Throwable) {
            fallback
        }

    fun setField(target: Any, name: String, value: Any?): Boolean =
        try {
            val field = findField(target.javaClass, name) ?: return false
            field.set(target, value)
            true
        } catch (_: Throwable) {
            false
        }

    fun setIntField(target: Any, name: String, value: Int): Boolean =
        try {
            val field = findField(target.javaClass, name) ?: return false
            field.setInt(target, value)
            true
        } catch (_: Throwable) {
            false
        }

    fun setFloatField(target: Any, name: String, value: Float): Boolean =
        try {
            val field = findField(target.javaClass, name) ?: return false
            field.setFloat(target, value)
            true
        } catch (_: Throwable) {
            false
        }

    fun setBooleanField(target: Any, name: String, value: Boolean): Boolean =
        try {
            val field = findField(target.javaClass, name) ?: return false
            field.setBoolean(target, value)
            true
        } catch (_: Throwable) {
            false
        }

    fun findMethod(owner: Class<*>, name: String, paramCount: Int): Method? {
        var cursor: Class<*>? = owner
        while (cursor != null && cursor != Any::class.java) {
            for (m in cursor.declaredMethods) {
                if (m.name == name && m.parameterCount == paramCount) {
                    m.isAccessible = true
                    return m
                }
            }
            cursor = cursor.superclass
        }
        return null
    }

    fun findMethod(owner: Class<*>, name: String, vararg params: Class<*>): Method? {
        var cursor: Class<*>? = owner
        while (cursor != null && cursor != Any::class.java) {
            try {
                val m = cursor.getDeclaredMethod(name, *params)
                m.isAccessible = true
                return m
            } catch (_: NoSuchMethodException) {
                cursor = cursor.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    fun invoke0(target: Any, name: String): Any? =
        try {
            findMethod(target.javaClass, name, 0)?.invoke(target)
        } catch (_: Throwable) {
            null
        }

    fun invoke1(target: Any, name: String, arg: Any?): Any? =
        try {
            findMethod(target.javaClass, name, 1)?.invoke(target, arg)
        } catch (_: Throwable) {
            null
        }

    fun hookMethod(method: Method?, hooker: XposedInterface.Hooker): Boolean {
        if (method == null) return false
        return Entry.Hooks.install(method, hooker, TAG)
    }

    fun hookMethod(
        owner: Class<*>,
        name: String,
        paramCount: Int,
        hooker: XposedInterface.Hooker,
    ): Boolean = hookMethod(findMethod(owner, name, paramCount), hooker)

    fun hookMethod(
        owner: Class<*>,
        name: String,
        vararg params: Class<*>,
        hooker: XposedInterface.Hooker,
    ): Boolean = hookMethod(findMethod(owner, name, *params), hooker)

    fun hookAllByName(owner: Class<*>, name: String, hooker: XposedInterface.Hooker): Int {
        var count = 0
        for (m in owner.declaredMethods) {
            if (m.name == name && hookMethod(m, hooker)) count++
        }
        return count
    }

    fun hookConstructor(ctor: Constructor<*>, hooker: XposedInterface.Hooker): Boolean {
        return try {
            ctor.isAccessible = true
            Entry.module?.deoptimize(ctor)
            SettingsHook.Reflect.attach(ctor, hooker, XposedInterface.ExceptionMode.PROTECTIVE)
            true
        } catch (error: Throwable) {
            Log.w(TAG, "Failed to hook constructor $ctor", error)
            false
        }
    }

    fun hookAllConstructors(owner: Class<*>, hooker: XposedInterface.Hooker): Int {
        var count = 0
        for (c in owner.declaredConstructors) {
            if (hookConstructor(c, hooker)) count++
        }
        return count
    }

    fun idOf(resources: Resources, name: String, pkg: String = "com.android.systemui"): Int {
        val key = "$pkg:id/$name"
        return resIdCache.getOrPut(key) {
            resources.getIdentifier(name, "id", pkg)
        }
    }

    fun readFlowValue(flow: Any?): Any? {
        if (flow == null) return null
        return try {
            val getter = findMethod(flow.javaClass, "getValue", 0) ?: return null
            getter.invoke(flow)
        } catch (_: Throwable) {
            null
        }
    }

    fun setFlowValue(flow: Any?, value: Any?): Boolean {
        if (flow == null) return false
        return try {
            val target = getField(flow, "\$\$delegate_0") ?: flow
            val setter = findMethod(target.javaClass, "setValue", 1) ?: return false
            setter.invoke(target, value)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Collect a host Kotlin Flow on a host CoroutineScope via SystemUI's JavaAdapter.alwaysCollectFlow. */
    fun collectHostFlow(scope: Any, flow: Any, onEach: (Any?) -> Unit): Any? {
        return try {
            val loader = scope.javaClass.classLoader ?: return null
            val adapter = Class.forName(
                hostClassName("com.android.systemui.util.kotlin", "JavaAdapter"),
                false,
                loader,
            )
            val method = adapter.declaredMethods.firstOrNull {
                it.name == "alwaysCollectFlow" && it.parameterCount == 3
            } ?: return null
            method.isAccessible = true
            val consumer = Consumer<Any?> { value ->
                try {
                    onEach(value)
                } catch (error: Throwable) {
                    Log.w(TAG, "Host flow consumer failed", error)
                }
            }
            method.invoke(null, scope, flow, consumer)
        } catch (error: Throwable) {
            Log.w(TAG, "Failed to collect host flow", error)
            null
        }
    }

    fun cancelHostJob(job: Any?) {
        if (job == null) return
        try {
            val cancel1 = findMethod(job.javaClass, "cancel", 1)
            if (cancel1 != null) {
                cancel1.invoke(job, null)
                return
            }
            findMethod(job.javaClass, "cancel", 0)?.invoke(job)
        } catch (_: Throwable) {
        }
    }

    fun unwrapLazy(value: Any?): Any? {
        if (value == null) return null
        if (value.javaClass.name.contains("Lazy") || value.javaClass.interfaces.any { it.name == "dagger.Lazy" }) {
            return invoke0(value, "get") ?: value
        }
        return value
    }

    fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
