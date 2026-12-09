package com.cinexaft.hypercontrol.hook.systemui

import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/** Uses the host's coroutine runtime for flows consumed by SystemUI. */
internal class HostFlowPair(private val loader: ClassLoader) {
    private val flow = loader.loadClass("kotlinx.coroutines.flow.Flow")
    private val function3 = loader.loadClass("kotlin.jvm.functions.Function3")
    private val function2 = loader.loadClass("kotlin.jvm.functions.Function2")
    private val flowKt = loader.loadClass("kotlinx.coroutines.flow.FlowKt")
    private val pairMethod = sequenceOf("flowCombine", "combine").mapNotNull { name ->
        try { flowKt.getDeclaredMethod(name, flow, flow, function3).apply { isAccessible = true } }
        catch (_: NoSuchMethodException) { null }
    }.firstOrNull()
    private val arrayMethod = if (pairMethod == null) flowKt.declaredMethods.singleOrNull { method ->
        val params = method.parameterTypes
        method.name == "combine" && params.size == 2 && params[0].componentType == flow && params[1] == function2
    }?.apply { isAccessible = true } else null
    private val pairConstructor = if (pairMethod == null && arrayMethod == null) {
        sequenceOf(
            "kotlinx.coroutines.flow.FlowKt__ZipKt\$combine\$\$inlined\$unsafeFlow\$1",
            "kotlinx.coroutines.flow.FlowKt__ZipKt\$combine\$\$inlined\$combineUnsafe\$FlowKt__ZipKt\$1"
        ).mapNotNull { name ->
            try {
                loader.loadClass(name).getDeclaredConstructor(flow, flow, function3).apply { isAccessible = true }
            } catch (_: ReflectiveOperationException) { null }
        }.firstOrNull() ?: throw NoSuchMethodException("no compatible two-flow combine implementation")
    } else null

    fun setting(value: Any?): Setting {
        val state = loader.loadClass("kotlinx.coroutines.flow.StateFlowKt")
            .getDeclaredMethod("MutableStateFlow", Any::class.java)
            .apply { isAccessible = true }.invoke(null, value)!!
        // The MutableStateFlow interface on marble omits the concrete setter.
        val setter = state.javaClass.getMethod("setValue", Any::class.java).apply { isAccessible = true }
        check(setter.returnType == Void.TYPE && !Modifier.isStatic(setter.modifiers))
        return Setting(state, setter)
    }

    fun reducer(transform: (Any?, Any?) -> Any?): Any = Proxy.newProxyInstance(
        loader, arrayOf(if (arrayMethod != null) function2 else function3)
    ) { proxy, method, args ->
        when (method.name) {
            "invoke" -> if (arrayMethod != null) {
                val values = args!![0] as Array<*>
                transform(values[0], values[1])
            } else transform(args!![0], args[1])
            "toString" -> "HyperControl flow transform"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.getOrNull(0)
            else -> null
        }
    }

    fun combine(first: Any?, second: Any?, transform: Any?): Any {
        pairMethod?.let { return it.invoke(null, first, second, transform)!! }
        arrayMethod?.let {
            val flows = ReflectArray.newInstance(flow, 2)
            ReflectArray.set(flows, 0, first)
            ReflectArray.set(flows, 1, second)
            return it.invoke(null, flows, transform)!!
        }
        return pairConstructor!!.newInstance(first, second, transform)
    }

    private val distinctMethod = try {
        flowKt.getMethod("distinctUntilChanged", flow).apply { isAccessible = true }
    } catch (_: NoSuchMethodException) { null }

    fun distinct(source: Any): Any = distinctMethod?.invoke(null, source) ?: source

    fun stateDecorator(type: Class<*>, current: (Any?) -> Any?): (Any, Any) -> Any {
        if (type == flow) return { _, combined -> combined }
        check(type.isInterface && flow.isAssignableFrom(type))
        val collect = flow.methods.single { it.name == "collect" && it.parameterCount == 2 }
        val stateValue = type.getMethod("getValue")
        val distinct = flowKt.getMethod("distinctUntilChanged", flow)
        return { source, combined ->
            val updates = distinct.invoke(null, combined)
            Proxy.newProxyInstance(loader, arrayOf(type)) { proxy, method, args ->
                val params = args ?: emptyArray()
                try {
                    when (method.name) {
                        "collect" -> collect.invoke(updates, *params)
                        "getValue" -> current(stateValue.invoke(source))
                        "getReplayCache" -> listOf(current(stateValue.invoke(source)))
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === params.getOrNull(0)
                        else -> method.invoke(source, *params)
                    }
                } catch (error: InvocationTargetException) {
                    // Coroutine cancellation must reach the host as its original exception.
                    throw error.targetException
                }
            }
        }
    }

    class Setting(val flow: Any, private val setter: Method) {
        fun set(value: Any?) { setter.invoke(flow, value) }
    }
}
