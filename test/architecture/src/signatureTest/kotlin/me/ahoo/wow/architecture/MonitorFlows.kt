/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.architecture

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.Frame
import org.objectweb.asm.tree.analysis.SourceInterpreter
import org.objectweb.asm.tree.analysis.SourceValue

/**
 * Which `Object` constructor parameters some class of [classFiles] locks on, whatever they are called.
 *
 * ASM's [SourceInterpreter] says which instructions produce each value of a method. From that come the moves of `Object`
 * values between parameters, fields and results, across the methods and lambdas of these classes; a parameter from
 * which one of them leads to a `monitorenter` is a monitor, whether its own class locks on it or one it is passed on to.
 */
internal class MonitorFlows(classFiles: Iterable<ByteArray>) {
    /** Where an `Object` is between the instructions of a method; [Monitor] is what a `monitorenter` takes. */
    private sealed interface Place

    private data class Field(val owner: String, val name: String) : Place

    private data class Parameter(val method: String, val index: Int) : Place

    private data class Result(val method: String) : Place

    private data object Monitor : Place

    private class Flow(val source: Place, val target: Place)

    private val monitors: Set<Place> = sourcesOfMonitors(classFiles.flatMap { flowsOf(it) })

    /** Whether the constructor of [owner], an internal name, with [descriptor] takes a monitor as parameter [index]. */
    fun isMonitor(owner: String, descriptor: String, index: Int): Boolean =
        Parameter(methodKey(owner, "<init>", descriptor), index) in monitors

    private fun sourcesOfMonitors(flows: List<Flow>): Set<Place> {
        val sources = flows.groupBy({ it.target }, { it.source })
        val reached = mutableSetOf<Place>()
        val pending = ArrayDeque<Place>(listOf(Monitor))
        while (pending.isNotEmpty()) {
            sources[pending.removeFirst()].orEmpty().filterTo(pending) { reached.add(it) }
        }
        return reached
    }

    private fun flowsOf(classFile: ByteArray): List<Flow> {
        val type = ClassNode()
        ClassReader(classFile).accept(type, ClassReader.SKIP_DEBUG)
        return type.methods.flatMap { MethodFlows(type.name, it).all() }
    }

    private class MethodFlows(owner: String, private val method: MethodNode) {
        private val key = methodKey(owner, method.name, method.desc)
        private val frames = Analyzer(SourceInterpreter()).analyze(owner, method)

        /** The `Object` parameters, by the local variable each comes in. */
        private val parameters: Map<Int, Parameter> = buildMap {
            var local = if ((method.access and Opcodes.ACC_STATIC) != 0) 0 else 1
            Type.getArgumentTypes(method.desc).forEachIndexed { index, type ->
                if (type.descriptor == OBJECT) put(local, Parameter(key, index))
                local += type.size
            }
        }

        /** An instruction without a frame is never reached. */
        fun all(): List<Flow> = method.instructions.filter { frameBefore(it) != null }.flatMap { flowsAt(it) }

        private fun flowsAt(insn: AbstractInsnNode): List<Flow> = when {
            insn.opcode == Opcodes.MONITORENTER -> into(Monitor, insn)
            insn.opcode == Opcodes.ARETURN && returnsObject(method.desc) -> into(Result(key), insn)
            insn is FieldInsnNode && insn.opcode == Opcodes.PUTFIELD ->
                fieldOf(insn)?.let { into(it, insn) }.orEmpty()
            insn is MethodInsnNode -> passed(insn, insn.desc, methodKey(insn.owner, insn.name, insn.desc))
            insn is InvokeDynamicInsnNode -> captured(insn)
            else -> emptyList()
        }

        /** A call moves its `Object` arguments into the parameters of [target], the first [receivers] of them aside. */
        private fun passed(
            insn: AbstractInsnNode,
            descriptor: String,
            target: String,
            receivers: Int = 0,
        ): List<Flow> {
            val arguments = Type.getArgumentTypes(descriptor)
            return arguments.indices.filter { arguments[it].descriptor == OBJECT }.flatMap { index ->
                into(Parameter(target, index - receivers), insn, depth = arguments.lastIndex - index)
            }
        }

        /** The body of a lambda takes what the lambda captures as its first parameters. */
        private fun captured(insn: InvokeDynamicInsnNode): List<Flow> {
            val body = insn.bsmArgs.filterIsInstance<Handle>().firstOrNull() ?: return emptyList()
            val receivers = if (body.tag == Opcodes.H_INVOKESTATIC || body.tag == Opcodes.H_NEWINVOKESPECIAL) 0 else 1
            return passed(insn, insn.desc, methodKey(body.owner, body.name, body.desc), receivers)
        }

        /** The moves into [target] of the value [depth] below the top of the stack before [insn]. */
        private fun into(target: Place, insn: AbstractInsnNode, depth: Int = 0): List<Flow> {
            val producers = mutableSetOf<AbstractInsnNode>()
            val pending = ArrayDeque(stackBefore(insn, depth))
            while (pending.isNotEmpty()) {
                val producer = pending.removeFirst()
                if (producers.add(producer)) pending += copiedBy(producer)
            }
            return producers.mapNotNull { placeOf(it) }.map { Flow(it, target) }
        }

        /** The producers of the value that [insn] only hands on; none when it makes one of its own. */
        private fun copiedBy(insn: AbstractInsnNode): Set<AbstractInsnNode> = when (insn.opcode) {
            Opcodes.ALOAD -> writersOf(insn as VarInsnNode)
            Opcodes.ASTORE, Opcodes.CHECKCAST, Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2 -> stackBefore(insn)
            else -> emptySet()
        }

        private fun placeOf(insn: AbstractInsnNode): Place? = when {
            // What no instruction of the method wrote came in as a parameter.
            insn is VarInsnNode && insn.opcode == Opcodes.ALOAD && writersOf(insn).isEmpty() -> parameters[insn.`var`]
            insn is FieldInsnNode && insn.opcode == Opcodes.GETFIELD -> fieldOf(insn)
            insn is MethodInsnNode && returnsObject(insn.desc) ->
                Result(methodKey(insn.owner, insn.name, insn.desc))
            else -> null
        }

        /** A coroutine keeps one local after another in the same `L$0`, so such a field says nothing of its values. */
        private fun fieldOf(insn: FieldInsnNode): Field? =
            Field(insn.owner, insn.name).takeIf { insn.desc == OBJECT && !insn.name.startsWith("L$") }

        private fun returnsObject(descriptor: String): Boolean = descriptor.endsWith(")$OBJECT")

        private fun frameBefore(insn: AbstractInsnNode): Frame<SourceValue>? =
            frames[method.instructions.indexOf(insn)]

        private fun stackBefore(insn: AbstractInsnNode, depth: Int = 0): Set<AbstractInsnNode> =
            checkNotNull(frameBefore(insn)).run { getStack(stackSize - 1 - depth).insns }

        private fun writersOf(load: VarInsnNode): Set<AbstractInsnNode> =
            checkNotNull(frameBefore(load)).getLocal(load.`var`).insns
    }

    private companion object {
        const val OBJECT = "Ljava/lang/Object;"

        fun methodKey(owner: String, name: String, descriptor: String): String = "$owner.$name$descriptor"
    }
}
