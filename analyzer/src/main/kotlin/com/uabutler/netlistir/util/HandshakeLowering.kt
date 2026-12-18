package com.uabutler.netlistir.util

import com.uabutler.netlistir.builder.util.VectorInterfaceStructure
import com.uabutler.netlistir.builder.util.WireInterfaceStructure
import com.uabutler.netlistir.netlist.InputWire
import com.uabutler.netlistir.netlist.Module
import com.uabutler.netlistir.netlist.MutableModule
import com.uabutler.netlistir.netlist.Node
import com.uabutler.netlistir.netlist.OutputWire
import com.uabutler.netlistir.netlist.PredefinedFunctionNode
import java.math.BigInteger

/**
 * Expands layer-3 handshake primitives (see the end of PredefinedFunction.kt) into ordinary gates and
 * registers. Called late on purpose: the compiler runs it after its transformer pipeline, just before
 * Verilog emission, and simengine runs it when building an Engine - so the primitives stay first-class
 * through everything else, retiming included, and neither of those two needs to know they exist.
 *
 * A module with no handshake primitives is returned untouched (not copied), so designs that don't use
 * layer 3 compile exactly as before.
 *
 * With `assertions`, which only the simulator asks for, it also adds SimulationAssertFunction checks for the
 * contract violations the primitives can see (a `seq` cut short, for one).
 */
object HandshakeLowering {

    private val PredefinedFunction.isHandshake
        get() = this is ValidDelayFunction || this is IslandControlFunction || this is LazyForkFunction ||
            this is AccumulatorFunction || this is StageTrackerFunction || this is ChannelBufferFunction ||
            this is TakeFrontFunction || this is DropFrontFunction || this is SpliceFunction || this is TrimLastFunction ||
            this is RegroupFunction || this is LaneScheduleFunction || this is LifecycleFlagQueueFunction || this is StageDelayFunction ||
            this is RamFifoFunction

    /** Whether [function] is a handshake primitive - one this lowers. */
    fun isHandshakePrimitive(function: PredefinedFunction) = function.isHandshake

    fun lower(modules: List<Module>, assertions: Boolean = false): List<Module> = modules.map { module ->
        val hasPrimitives = module.getBodyNodes().any { it is PredefinedFunctionNode && it.predefinedFunction.isHandshake }
        if (hasPrimitives) module.toMutableModule().also { lowerModule(it, assertions) } else module
    }

    private fun lowerModule(module: MutableModule, assertions: Boolean) {
        module.getBodyNodes()
            .filterIsInstance<PredefinedFunctionNode>()
            .filter { it.predefinedFunction.isHandshake }
            .forEach { node ->
                // Detach the primitive, keeping where each input came from and where each output went.
                val sources = node.inputWires().map { module.getConnectionForInputWire(it).source }
                val sinks = node.outputWires().map { output -> module.getConnectionsForOutputWire(output).map { it.sink } }
                node.inputWires().forEach { module.disconnect(it) }
                sinks.flatten().forEach { module.disconnect(it) }
                module.removeNode(node)

                val gates = Gates(module, node.name(), node.origin ?: node)
                val outputs = when (val function = node.predefinedFunction) {
                    is ValidDelayFunction ->
                        if (function.lane) validLane(gates, function, sources)
                        else if (function.held) sources.dropLast(1).map { gates.delay(it, function.depth, holdUnless = sources.last()) }
                        else sources.map { gates.delay(it, function.depth) }
                    is IslandControlFunction -> islandControl(gates, function, sources)
                    is LazyForkFunction -> lazyFork(gates, function, sources)
                    is AccumulatorFunction -> accumulator(gates, function, sources)
                    is StageTrackerFunction -> stageTracker(gates, function, sources, assertions, module.invocation.gaplFunctionName)
                    is ChannelBufferFunction -> channelBuffer(gates, function, sources)
                    is RamFifoFunction -> ramFifo(gates, function, sources)
                    is TakeFrontFunction -> takeFront(gates, function, sources)
                    is DropFrontFunction -> dropFront(gates, function, sources)
                    is SpliceFunction -> splice(gates, function, sources)
                    is TrimLastFunction -> trimLast(gates, function, sources)
                    is RegroupFunction -> regroup(gates, function, sources)
                    is LaneScheduleFunction -> laneSchedule(gates, function)
                    is LifecycleFlagQueueFunction -> lifecycleFlagQueue(gates, function, sources, assertions, module.invocation.gaplFunctionName)
                    is StageDelayFunction ->
                        if (function.held) sources.dropLast(1).map { gates.delay(it, function.depth, holdUnless = sources.last()) }
                        else sources.map { gates.delay(it, function.depth) }
                    else -> error("not a handshake primitive: $function")
                }

                outputs.zip(sinks).forEach { (output, outputSinks) -> outputSinks.forEach { module.connect(it, output) } }
            }
    }

    // See IslandControlFunction for the behaviour this implements. Returns its outputs, in IO order.
    private fun islandControl(gates: Gates, function: IslandControlFunction, sources: List<OutputWire>): List<OutputWire> {
        if (function.depth > 0) return when {
            function.lane -> laneControl(gates, function, sources)
            function.accumulator -> pipelinedAccumulatorControl(gates, function, sources)
            function.pipelinedCallee -> pipelinedCalleeControl(gates, function, sources)
            else -> pipelinedIslandControl(gates, function, sources)
        }
        val inValid = (0 until function.inputCount).map { sources[function.inValid(it)] }
        val outReady = (0 until function.outputCount).map { sources[function.outReady(it)] }
        val lasts = (0 until function.lastCount).map { sources[function.lastIn(it)] }
        val allValid = gates.and(inValid)
        val produced = (0 until function.outputCount).map { if (function.producedByCallee) sources[function.produced(it)] else allValid }

        // One done bit per output; with a single output it is never set, so it is just 0.
        val doneRegisters = if (function.outputCount > 1) List(function.outputCount) { gates.register() } else emptyList()
        val done = doneRegisters.map { it.second }.ifEmpty { listOf(gates.constant(false)) }

        val outValid = produced.zip(done) { p, d -> gates.and(listOf(p, gates.not(d))) }
        val taken = outValid.zip(outReady) { v, r -> gates.and(listOf(v, r)) }
        val settled = (0 until function.outputCount).map { gates.or(listOf(done[it], taken[it], gates.not(produced[it]))) }
        val fire = gates.and(listOf(allValid) + settled)

        doneRegisters.forEachIndexed { o, (next, _) ->
            gates.drive(next, gates.and(listOf(gates.not(fire), gates.or(listOf(done[o], taken[o])))))
        }

        val accumulatorOutputs = if (function.accumulator) listOf(sources[function.accumulatorLastIn], fire) else emptyList()
        return List(function.inputCount) { fire } + outValid + lasts + accumulatorOutputs
    }

    /*
     * An accumulator's step pipelined `depth` deep (stage 2d step 2). The step and the accumulator form a loop, so
     * one item is in flight at a time: the inputs are taken only once every stage is empty, and the item's state is
     * stored (`store`) as it leaves the head with every output it produces taken - one item per depth + 1 cycles.
     * Built for one context; more (map_channels, 2d step 4) would hold one item in flight per lane.
     */
    private fun pipelinedAccumulatorControl(gates: Gates, function: IslandControlFunction, sources: List<OutputWire>): List<OutputWire> {
        val outputs = function.outputCount
        val inValid = (0 until function.inputCount).map { sources[function.inValid(it)] }
        val outReady = (0 until outputs).map { sources[function.outReady(it)] }
        val producedIn = (0 until outputs).map { sources[function.produced(it)] }
        val lastsIn = (0 until function.lastCount).map { sources[function.lastIn(it)] }
        val accumulatorLastIn = sources[function.accumulatorLastIn]
        val allValid = gates.and(inValid)

        // Stage by stage: valid, what the item produces, the island's `last` flags, the accumulator's `last`.
        val width = 1 + outputs + function.lastCount + 1
        val stages = List(function.depth) { gates.registers(width) }
        val head = stages.last().second
        val headValid = head[0]
        val headProduced = (0 until outputs).map { gates.and(listOf(headValid, head[1 + it])) }

        val doneRegisters = if (outputs > 1) List(outputs) { gates.register() } else emptyList()
        val done = doneRegisters.map { it.second }.ifEmpty { listOf(gates.constant(false)) }
        val doneOf = { o: Int -> done[minOf(o, done.lastIndex)] }
        val outValid = (0 until outputs).map { gates.and(listOf(headProduced[it], gates.not(doneOf(it)))) }
        val taken = outValid.zip(outReady) { v, r -> gates.and(listOf(v, r)) }
        val settled = (0 until outputs).map { gates.or(listOf(doneOf(it), taken[it], gates.not(headProduced[it]))) }
        val enable = gates.and(settled)
        val store = gates.and(listOf(headValid, enable))

        // One item at a time: it enters only into an empty pipeline. With at most one valid stage, "empty" is one
        // register - set as the item enters, cleared as it leaves the head - not an OR over every stage, which would
        // put a depth-long chain in front of the inputs' ready.
        val (busyNext, busy) = gates.register()
        val fire = gates.and(listOf(allValid, gates.not(busy)))
        gates.drive(busyNext, gates.or(listOf(fire, gates.and(listOf(busy, gates.not(store))))))
        val entering = listOf(fire) + producedIn + lastsIn + accumulatorLastIn
        stages.forEachIndexed { k, (next, current) ->
            val previous = if (k == 0) entering else stages[k - 1].second
            next.indices.forEach { gates.drive(next[it], gates.mux(enable, current[it], previous[it])) }
        }
        doneRegisters.forEachIndexed { o, (next, _) ->
            gates.drive(next, gates.and(listOf(gates.not(enable), gates.or(listOf(done[o], taken[o])))))
        }

        val headLasts = head.subList(1 + outputs, 1 + outputs + function.lastCount)
        return List(function.inputCount) { fire } + outValid + headLasts + head.last() + store + enable
    }

    /*
     * One lane of a step shared among lanes (2d step 4; see IslandControlFunction.lane). As the accumulator's control,
     * but the item enters only on `grant`, the pipeline never stalls, and the outputs are offered after the item has
     * left: a pending bit per output, set as the item leaves if it produces that output, cleared once taken. The lane's
     * next item waits until nothing is pending - or all that is, is taken as it enters, or a lane at a steady one item
     * per turn would lose every other turn.
     */
    private fun laneControl(gates: Gates, function: IslandControlFunction, sources: List<OutputWire>): List<OutputWire> {
        val outputs = function.outputCount
        val inValid = (0 until function.inputCount).map { sources[function.inValid(it)] }
        val outReady = (0 until outputs).map { sources[function.outReady(it)] }
        val producedIn = (0 until outputs).map { sources[function.produced(it)] }
        val accumulatorLastIn = sources[function.accumulatorLastIn]
        val grant = sources[function.grant]

        val width = 1 + outputs + 1
        val stages = List(function.depth) { gates.registers(width) }
        val head = stages.last().second
        val store = head[0]

        val pending = List(outputs) { gates.register() }
        val outValid = pending.map { it.second }
        val taken = outValid.zip(outReady) { v, r -> gates.and(listOf(v, r)) }
        pending.forEachIndexed { o, (next, current) ->
            gates.drive(next, gates.or(listOf(gates.and(listOf(store, head[1 + o])), gates.and(listOf(current, gates.not(taken[o]))))))
        }
        // Turns come every period >= depth + 1 cycles, so the lane's last item has left by its next turn: no busy bit.
        val waiting = gates.or(outValid.zip(taken) { v, t -> gates.and(listOf(v, gates.not(t))) })
        val fire = gates.and(listOf(gates.and(inValid), grant, gates.not(waiting)))
        val entering = listOf(fire) + producedIn + accumulatorLastIn
        stages.forEachIndexed { k, (next, _) ->
            val previous = if (k == 0) entering else stages[k - 1].second
            next.indices.forEach { gates.drive(next[it], previous[it]) }
        }

        return List(function.inputCount) { fire } + outValid + head.last() + store + gates.constant(true)
    }

    /*
     * One `@valid` lane of a shared loop step (see ValidDelayFunction.lane). `waiting` is set by an item arriving off
     * its turn and cleared by the turn; the item enters on the turn, arriving or waiting, its `last` taken live or as
     * held. The pipeline of what entered never stalls; the outputs are the arriving item's valid and `last`, delayed
     * a fixed depth + period.
     */
    private fun validLane(gates: Gates, function: ValidDelayFunction, sources: List<OutputWire>): List<OutputWire> {
        val arrive = sources[0]
        val lastIn = sources[function.accumulatorLast]
        val grant = sources[function.grant]

        val (waitingNext, waiting) = gates.register()
        gates.drive(waitingNext, gates.and(listOf(gates.or(listOf(arrive, waiting)), gates.not(grant))))
        val (heldLastNext, heldLast) = gates.register()
        gates.drive(heldLastNext, gates.mux(arrive, heldLast, lastIn))
        val enter = gates.and(listOf(grant, gates.or(listOf(arrive, waiting))))
        val enteringLast = gates.mux(waiting, lastIn, heldLast)

        val stages = List(function.depth) { gates.registers(2) }
        stages.forEachIndexed { k, (next, _) ->
            val previous = if (k == 0) listOf(enter, enteringLast) else stages[k - 1].second
            next.indices.forEach { gates.drive(next[it], previous[it]) }
        }
        val head = stages.last().second

        val latency = function.depth + function.period
        return listOf(gates.delay(arrive, latency), gates.delay(lastIn, latency), head[0], head[1], waiting)
    }

    /*
     * A one-hot ring of `period` registers, advancing every cycle. Registers reset to 0, so slot 0's is stored
     * inverted: all zeros is slot 0's turn.
     */
    private fun laneSchedule(gates: Gates, function: LaneScheduleFunction): List<OutputWire> {
        val ring = List(function.period) { gates.register() }
        val hot = ring.mapIndexed { k, (_, current) -> if (k == 0) gates.not(current) else current }
        ring.forEachIndexed { k, (next, _) ->
            val previous = hot[(k - 1 + function.period) % function.period]
            gates.drive(next, if (k == 0) gates.not(previous) else previous)
        }
        val select = (0 until LaneScheduleFunction.selectBits(function.lanes)).map { bit ->
            gates.or((0 until function.lanes).filter { (it shr bit) and 1 == 1 }.map { hot[it] })
        }
        return hot.take(function.lanes) + select
    }

    /*
     * Coercion C over a pipelined @valid callee (stage 2d step 2): the pipeline is the callee's own, its outputs'
     * valids arriving as `produced`, possibly at different latencies. `enable` - every produced output taken, or
     * none produced - advances the callee (its `island$$enable`), and the inputs are taken when it does. A done bit
     * marks an output already taken from the callee's current, frozen values, so it clears whenever they change.
     */
    private fun pipelinedCalleeControl(gates: Gates, function: IslandControlFunction, sources: List<OutputWire>): List<OutputWire> {
        val outputs = function.outputCount
        val inValid = (0 until function.inputCount).map { sources[function.inValid(it)] }
        val outReady = (0 until outputs).map { sources[function.outReady(it)] }
        val produced = (0 until outputs).map { sources[function.produced(it)] }
        val lasts = (0 until function.lastCount).map { sources[function.lastIn(it)] }
        val allValid = gates.and(inValid)

        val doneRegisters = if (outputs > 1) List(outputs) { gates.register() } else emptyList()
        val done = doneRegisters.map { it.second }.ifEmpty { listOf(gates.constant(false)) }
        val doneOf = { o: Int -> done[minOf(o, done.lastIndex)] }
        val outValid = (0 until outputs).map { gates.and(listOf(produced[it], gates.not(doneOf(it)))) }
        val taken = outValid.zip(outReady) { v, r -> gates.and(listOf(v, r)) }
        val settled = (0 until outputs).map { gates.or(listOf(doneOf(it), taken[it], gates.not(produced[it]))) }
        val enable = gates.and(settled)
        doneRegisters.forEachIndexed { o, (next, _) ->
            gates.drive(next, gates.and(listOf(gates.not(enable), gates.or(listOf(done[o], taken[o])))))
        }
        // Spaced (2d step 3): which of the last spacing - 1 enabled cycles took an item; none may have. Items are that
        // far apart, so at most one bit of the chain is set: `busy` (one register, set by a take, cleared as the bit
        // shifts out) says so without an OR over the chain.
        val recent = List(function.spacing - 1) { gates.register() }
        val busy = recent.takeIf { it.isNotEmpty() }?.let { gates.register() }
        val clear = busy?.let { gates.not(it.second) }
        val inReady = gates.and(listOfNotNull(allValid, enable, clear))
        recent.forEachIndexed { i, (next, current) ->
            gates.drive(next, gates.mux(enable, current, if (i == 0) inReady else recent[i - 1].second))
        }
        busy?.let { (next, current) ->
            val leaving = gates.and(listOf(current, gates.not(recent.last().second)))
            gates.drive(next, gates.mux(enable, current, gates.or(listOf(inReady, leaving))))
        }
        val calleeValid = clear?.let { inValid.map { valid -> gates.and(listOf(valid, it)) } }.orEmpty()
        return List(function.inputCount) { inReady } + outValid + lasts + enable + calleeValid
    }

    /*
     * A coercion-B island whose callee retiming gave `depth` cycles of latency (stage 2d). The item at the head of a
     * `depth`-stage valid (and `last`) pipeline is the one the callee is presenting; `enable` - every output has
     * taken the head, or there is none - advances the pipeline and, through the callee's `island$$enable`, its
     * registers. The inputs are taken whenever they are all valid and it advances; otherwise a bubble enters.
     */
    private fun pipelinedIslandControl(gates: Gates, function: IslandControlFunction, sources: List<OutputWire>): List<OutputWire> {
        val inValid = (0 until function.inputCount).map { sources[function.inValid(it)] }
        val outReady = (0 until function.outputCount).map { sources[function.outReady(it)] }
        val lastsIn = (0 until function.lastCount).map { sources[function.lastIn(it)] }
        val allValid = gates.and(inValid)

        // Stage by stage, the valid and the `last` flags: registers now, driven once enable exists.
        val stages = List(function.depth) { gates.registers(1 + function.lastCount) }
        val head = stages.last().second
        val headValid = head[0]

        val doneRegisters = if (function.outputCount > 1) List(function.outputCount) { gates.register() } else emptyList()
        val done = doneRegisters.map { it.second }.ifEmpty { listOf(gates.constant(false)) }
        val doneOf = { o: Int -> done[minOf(o, done.lastIndex)] }
        val outValid = (0 until function.outputCount).map { gates.and(listOf(headValid, gates.not(doneOf(it)))) }
        val taken = outValid.zip(outReady) { v, r -> gates.and(listOf(v, r)) }
        val settled = (0 until function.outputCount).map { gates.or(listOf(doneOf(it), taken[it], gates.not(headValid))) }
        val enable = gates.and(settled)

        stages.forEachIndexed { k, (next, current) ->
            val previous = if (k == 0) listOf(allValid) + lastsIn else stages[k - 1].second
            next.indices.forEach { gates.drive(next[it], gates.mux(enable, current[it], previous[it])) }
        }
        doneRegisters.forEachIndexed { o, (next, _) ->
            gates.drive(next, gates.and(listOf(gates.not(enable), gates.or(listOf(done[o], taken[o])))))
        }

        val inReady = gates.and(listOf(allValid, enable))
        return List(function.inputCount) { inReady } + outValid + head.drop(1) + enable
    }

    // See LazyForkFunction. Returns its outputs, in IO order.
    private fun lazyFork(gates: Gates, function: LazyForkFunction, sources: List<OutputWire>): List<OutputWire> {
        val inValid = sources[0]
        val outReady = (0 until function.branchCount).map { sources[1 + it] }
        val outValid = (0 until function.branchCount).map { k -> gates.and(listOf(inValid) + outReady.filterIndexed { j, _ -> j != k }) }
        return listOf(gates.and(outReady)) + outValid
    }

    // See AccumulatorFunction. Returns `current`, bit by bit, then `in_lifecycle`.
    private fun accumulator(gates: Gates, function: AccumulatorFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val init = sources.subList(0, width)
        val next = sources.subList(width, 2 * width)
        val fire = sources[2 * width]
        val last = sources[2 * width + 1]

        val (flagNext, inLifecycle) = gates.register()
        gates.drive(flagNext, gates.mux(fire, inLifecycle, gates.not(last)))

        val (stateNext, state) = gates.registers(width)
        stateNext.indices.forEach { gates.drive(stateNext[it], gates.mux(fire, state[it], next[it])) }

        return List(width) { gates.mux(inLifecycle, init[it], state[it]) } + inLifecycle
    }

    /*
     * A per-lifecycle beat count over 0..max, saturating at max and back to 0 after a `last`: one register per value
     * after 0, one-hot, so the all-zero reset is 0. `at[v]` is high while the count is v.
     */
    private class BeatCounter(gates: Gates, max: Int) {
        private val registers = (1..max).map { gates.register() }
        val at: List<OutputWire> = registers.map { it.second }.let { later ->
            listOf(if (later.isEmpty()) gates.constant(true) else gates.not(gates.or(later))) + later
        }

        fun advance(gates: Gates, fire: OutputWire, last: OutputWire) {
            registers.forEachIndexed { r, (next, current) ->
                val value = r + 1
                val reached = if (value == registers.size) gates.or(listOf(at[value - 1], at[value])) else at[value - 1]
                gates.drive(next, gates.mux(fire, current, gates.and(listOf(reached, gates.not(last)))))
            }
        }
    }

    // See TakeFrontFunction. Returns `in_ready`, `out_valid`, `out_last`, then `out_data` bit by bit.
    private fun takeFront(gates: Gates, function: TakeFrontFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val inValid = sources[0]
        val inLast = sources[1]
        val inData = sources.subList(2, 2 + width)
        val outReady = sources[2 + width]
        val enable = sources[3 + width]
        val cutBeat = (function.count - 1) / function.lanes.size          // the beat holding lane n - 1
        val keptLanes = function.count - cutBeat * function.lanes.size    // its lanes that survive, 1..w

        val counter = BeatCounter(gates, cutBeat + 1)                     // cutBeat + 1: swallowing the rest
        val emitting = gates.not(counter.at[cutBeat + 1])
        val cut = counter.at[cutBeat]
        val inReady = gates.or(listOf(gates.not(emitting), outReady))
        counter.advance(gates, gates.and(listOf(inValid, inReady, enable)), inLast)

        val zeroed = function.lanes.drop(keptLanes).flatten().toSet()
        val keep = gates.not(cut)
        val outData = inData.mapIndexed { bit, source -> if (bit in zeroed) gates.and(listOf(source, keep)) else source }
        return listOf(inReady, gates.and(listOf(inValid, emitting)), gates.or(listOf(inLast, cut))) + outData
    }

    /*
     * See DropFrontFunction. Returns `in_ready`, `out_valid`, `out_last`, then `out_data` bit by bit. With a shift of
     * s lanes, `held` says the last beat taken waits in `carry` for the head of the next; `flush` says it was the
     * lifecycle's last, so its tail leaves alone, zero-filled, while the input waits.
     */
    private fun dropFront(gates: Gates, function: DropFrontFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val lanes = function.lanes
        val inValid = sources[0]
        val inLast = sources[1]
        val inData = sources.subList(2, 2 + width)
        val outReady = sources[2 + width]
        val wholeBeats = function.count / lanes.size
        val shift = function.count % lanes.size

        val counter = BeatCounter(gates, wholeBeats)
        val kept = counter.at[wholeBeats]
        if (shift == 0) {
            val inReady = gates.or(listOf(gates.not(kept), outReady))
            counter.advance(gates, gates.and(listOf(inValid, inReady)), inLast)
            return listOf(inReady, gates.and(listOf(inValid, kept)), inLast) + inData
        }

        val (heldNext, held) = gates.register()
        val (flushNext, flush) = gates.register()
        val (carryNext, carry) = gates.registers(width)
        val notFlush = gates.not(flush)
        val waitingForMore = gates.and(listOf(gates.not(held), gates.not(inLast)))   // a first beat, only stored
        val inReady = gates.and(listOf(notFlush, gates.or(listOf(gates.not(kept), outReady, waitingForMore))))
        val fire = gates.and(listOf(inValid, inReady))
        counter.advance(gates, fire, inLast)
        val take = gates.and(listOf(fire, kept))

        val outValid = gates.or(listOf(flush, gates.and(listOf(kept, inValid, notFlush, gates.or(listOf(held, inLast))))))
        val outLast = gates.or(listOf(flush, gates.and(listOf(kept, gates.not(held), inLast))))

        // Output lane j: the tail lane j + s - of the held beat, or (alone at the last) of this one - then the head of
        // this beat, or zeros.
        val fromCarry = gates.or(listOf(held, flush))
        val headPresent = gates.and(listOf(held, notFlush))
        val outData = arrayOfNulls<OutputWire>(width)
        lanes.forEachIndexed { j, bits ->
            val tail = j < lanes.size - shift
            val source = lanes[if (tail) j + shift else j - (lanes.size - shift)]
            bits.zip(source).forEach { (bit, from) ->
                outData[bit] = if (tail) gates.mux(fromCarry, inData[from], carry[from]) else gates.and(listOf(inData[from], headPresent))
            }
        }

        carryNext.indices.forEach { gates.drive(carryNext[it], gates.mux(take, carry[it], inData[it])) }
        gates.drive(heldNext, gates.mux(flush, gates.mux(take, held, gates.or(listOf(held, gates.not(inLast)))), gates.and(listOf(held, gates.not(outReady)))))
        gates.drive(flushNext, gates.mux(flush, gates.and(listOf(take, held, inLast)), gates.not(outReady)))
        return listOf(inReady, outValid, outLast) + outData.map { it!! }
    }

    /*
     * See SpliceFunction. Returns `a_ready`, `b_ready`, `out_valid`, `out_last`, then `out_data` bit by bit. Phase A
     * (`inB` low) takes a lifecycle of a: its whole beats inside n pass, beat n / w leaves its first s lanes in
     * `carry`, the rest are swallowed. Phase B takes a lifecycle of b: each beat leaves joined with the carry, its
     * tail becoming the next carry, and after its last a `flush` cycle sends the final carry alone.
     */
    private fun splice(gates: Gates, function: SpliceFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val lanes = function.lanes
        val w = lanes.size
        val aValid = sources[0]
        val aLast = sources[1]
        val aData = sources.subList(2, 2 + width)
        val bValid = sources[2 + width]
        val bLast = sources[3 + width]
        val bData = sources.subList(4 + width, 4 + 2 * width)
        val outReady = sources[4 + 2 * width]
        val wholeBeats = function.count / w
        val shift = function.count % w

        val (inBNext, inB) = gates.register()
        val notInB = gates.not(inB)
        val counter = BeatCounter(gates, wholeBeats + 1)                 // wholeBeats: the cut beat; + 1: the rest
        val passing = gates.or(counter.at.take(wholeBeats).ifEmpty { listOf(gates.constant(false)) })
        val aReady = gates.and(listOf(notInB, gates.or(listOf(gates.not(passing), outReady))))
        val aFire = gates.and(listOf(aValid, aReady))
        counter.advance(gates, aFire, aLast)

        if (shift == 0) {
            val bReady = gates.and(listOf(inB, outReady))
            val bFire = gates.and(listOf(bValid, bReady))
            gates.drive(inBNext, gates.mux(inB, gates.and(listOf(aFire, aLast)), gates.not(gates.and(listOf(bFire, bLast)))))
            val outValid = gates.mux(inB, gates.and(listOf(aValid, passing)), bValid)
            val outLast = gates.and(listOf(inB, bLast))
            return listOf(aReady, bReady, outValid, outLast) + aData.indices.map { gates.mux(inB, aData[it], bData[it]) }
        }

        val (flushNext, flush) = gates.register()
        val bReady = gates.and(listOf(inB, gates.not(flush), outReady))
        val bFire = gates.and(listOf(bValid, bReady))
        val storeHeader = gates.and(listOf(aFire, counter.at[wholeBeats]))

        // The carry: lane j < s of the output's next beat - from a's cut beat, then from each b beat's tail.
        val carry = (0 until shift).map { j ->
            lanes[j].indices.map { t ->
                val (next, current) = gates.register()
                val fromB = bData[lanes[w - shift + j][t]]
                val fromA = aData[lanes[j][t]]
                gates.drive(next, gates.mux(storeHeader, gates.mux(bFire, current, fromB), fromA))
                current
            }
        }
        gates.drive(flushNext, gates.mux(flush, gates.and(listOf(bFire, bLast)), gates.not(outReady)))
        gates.drive(inBNext, gates.mux(inB, gates.and(listOf(aFire, aLast)), gates.not(gates.and(listOf(flush, outReady)))))

        val outValid = gates.mux(inB, gates.and(listOf(aValid, passing)), gates.or(listOf(flush, bValid)))
        val outLast = gates.and(listOf(inB, flush))
        val bHead = gates.and(listOf(inB, gates.not(flush)))
        val outData = arrayOfNulls<OutputWire>(width)
        lanes.forEachIndexed { j, bits ->
            bits.forEachIndexed { t, bit ->
                val phaseB = if (j < shift) carry[j][t] else gates.and(listOf(bData[lanes[j - shift][t]], bHead))
                outData[bit] = gates.mux(inB, aData[bit], phaseB)
            }
        }
        return listOf(aReady, bReady, outValid, outLast) + outData.map { it!! }
    }

    /*
     * See TrimLastFunction. Returns `in_ready`, `out_valid`, `out_last`, then `out_data` bit by bit. `pending` says a
     * beat waits in `held` for the next to show whether it is the last kept; `flush` says the next was a kept last,
     * now held, which leaves alone while the input waits.
     */
    private fun trimLast(gates: Gates, function: TrimLastFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val inValid = sources[0]
        val inLast = sources[1]
        val inEmpty = sources[2]
        val inData = sources.subList(3, 3 + width)
        val outReady = sources[3 + width]

        val (pendingNext, pending) = gates.register()
        val (flushNext, flush) = gates.register()
        val (heldNext, held) = gates.registers(width)
        val notPending = gates.not(pending)
        val inReady = gates.and(listOf(gates.not(flush), gates.or(listOf(outReady, gates.and(listOf(notPending, gates.not(inLast)))))))
        val fire = gates.and(listOf(inValid, inReady))
        val dropped = gates.and(listOf(pending, inLast, inEmpty))       // the held beat is the last kept

        val outValid = gates.or(listOf(flush, gates.and(listOf(inValid, gates.or(listOf(pending, inLast))))))
        val outLast = gates.or(listOf(flush, gates.and(listOf(notPending, inLast)), dropped))
        val fromHeld = gates.or(listOf(flush, pending))
        val outData = inData.indices.map { gates.mux(fromHeld, inData[it], held[it]) }

        heldNext.indices.forEach { gates.drive(heldNext[it], gates.mux(fire, held[it], inData[it])) }
        val pendingAfter = gates.mux(pending, gates.not(inLast), gates.not(dropped))
        gates.drive(pendingNext, gates.mux(flush, gates.mux(fire, pending, pendingAfter), gates.not(outReady)))
        gates.drive(flushNext, gates.mux(flush, gates.and(listOf(fire, pending, inLast, gates.not(inEmpty))), gates.not(outReady)))
        return listOf(inReady, outValid, outLast) + outData
    }

    // A slot count over 0..slots-1, one-hot over 1.., which steps on `fire` and goes back to 0 on `wrap`.
    private class SlotCounter(gates: Gates, slots: Int) {
        private val registers = (1 until slots).map { gates.register() }
        val at: List<OutputWire> = registers.map { it.second }.let { later ->
            listOf(if (later.isEmpty()) gates.constant(true) else gates.not(gates.or(later))) + later
        }

        fun advance(gates: Gates, fire: OutputWire, wrap: OutputWire) {
            registers.forEachIndexed { r, (next, current) ->
                gates.drive(next, gates.mux(fire, current, gates.and(listOf(at[r], gates.not(wrap)))))
            }
        }
    }

    // See RegroupFunction. Returns `in_ready`, `out_valid`, `out_last`, then `out_data` bit by bit.
    private fun regroup(gates: Gates, function: RegroupFunction, sources: List<OutputWire>): List<OutputWire> {
        val inValid = sources[0]
        val inLast = sources[1]
        val inData = sources.subList(2, 2 + function.inWidth)
        val outReady = sources[2 + function.inWidth]
        val enable = sources[3 + function.inWidth]
        val inLanes = function.inLanes
        val outLanes = function.outLanes
        val outData = arrayOfNulls<OutputWire>(function.outWidth)

        if (function.gathers) {
            val slots = outLanes.size / inLanes.size
            val counter = SlotCounter(gates, slots)
            val emit = gates.or(listOf(counter.at[slots - 1], inLast))
            val inReady = gates.or(listOf(gates.not(emit), outReady))
            val fire = gates.and(listOf(inValid, inReady, enable))
            counter.advance(gates, fire, emit)

            // Slot j of the output: the beat stored there, or this beat if it is slot j's, or zero if it is later.
            val stored = (0 until slots - 1).map { j ->
                val (next, current) = gates.registers(function.inWidth)
                val store = gates.and(listOf(fire, counter.at[j], gates.not(emit)))
                next.indices.forEach { gates.drive(next[it], gates.mux(store, current[it], inData[it])) }
                current
            }
            (0 until slots).forEach { j ->
                val later = gates.or(counter.at.take(j).ifEmpty { listOf(gates.constant(false)) })
                inLanes.forEachIndexed { l, bits ->
                    bits.forEachIndexed { t, bit ->
                        val value = if (j == slots - 1) gates.and(listOf(inData[bit], counter.at[j]))
                            else gates.and(listOf(gates.mux(counter.at[j], stored[j][bit], inData[bit]), gates.not(later)))
                        outData[outLanes[j * inLanes.size + l][t]] = value
                    }
                }
            }
            return listOf(inReady, gates.and(listOf(inValid, emit)), inLast) + outData.map { it!! }
        }

        // Scattering: the input waits while its slices leave, slice j while the count is j.
        val slots = inLanes.size / outLanes.size
        val counter = SlotCounter(gates, slots)
        val lastSlice = counter.at[slots - 1]
        counter.advance(gates, gates.and(listOf(inValid, outReady, enable)), lastSlice)
        outLanes.forEachIndexed { m, bits ->
            bits.forEachIndexed { t, bit ->
                outData[bit] = gates.or((0 until slots).map { j -> gates.and(listOf(counter.at[j], inData[inLanes[j * outLanes.size + m][t]])) })
            }
        }
        return listOf(gates.and(listOf(outReady, lastSlice)), inValid, gates.and(listOf(inLast, lastSlice))) + outData.map { it!! }
    }

    /*
     * See LifecycleFlagQueueFunction. Returns `outer_last`, then (`@ready_valid`) `room`. The flags sit in `capacity`
     * slots packed from slot 0, the oldest there, each with an occupied bit; a pop shifts every slot down one and a
     * push lands in the first free slot after that. A pop from an empty queue takes the flag pushed that cycle.
     */
    private fun lifecycleFlagQueue(
        gates: Gates,
        function: LifecycleFlagQueueFunction,
        sources: List<OutputWire>,
        assertions: Boolean,
        where: String,
    ): List<OutputWire> {
        val flag = sources[function.flag]
        if (function.capacity == 0) return listOf(flag)
        val enable = if (function.held) listOf(sources[function.enable]) else emptyList()
        val push = gates.and(listOfNotNull(
            sources[function.inValid], if (function.readyValid) sources[function.inReady] else null,
            if (function.innerIn) sources[function.inEnd] else null,
        ) + enable)
        val pop = gates.and(listOfNotNull(
            sources[function.outValid], if (function.readyValid) sources[function.outReady] else null,
            if (function.innerOut) sources[function.outEnd] else null,
        ) + enable)

        val slots = List(function.capacity) { gates.register() to gates.register() }    // (occupied, flag)
        val occupied = slots.map { it.first.second }
        val flags = slots.map { it.second.second }
        val head = gates.mux(occupied[0], flag, flags[0])
        val bypass = gates.and(listOf(pop, gates.not(occupied[0])))
        val shift = gates.and(listOf(pop, occupied[0]))
        val store = gates.and(listOf(push, gates.not(bypass)))

        val after = slots.indices.map { i ->
            val nextOccupied = occupied.getOrNull(i + 1) ?: gates.constant(false)
            val nextFlag = flags.getOrNull(i + 1) ?: flags[i]
            gates.mux(shift, occupied[i], nextOccupied) to gates.mux(shift, flags[i], nextFlag)
        }
        slots.forEachIndexed { i, (occupiedRegister, flagRegister) ->
            val (stillOccupied, stillFlag) = after[i]
            val writeHere = gates.and(listOfNotNull(store, gates.not(stillOccupied), if (i == 0) null else after[i - 1].first))
            gates.drive(occupiedRegister.first, gates.or(listOf(stillOccupied, writeHere)))
            gates.drive(flagRegister.first, gates.mux(writeHere, stillFlag, flag))
        }

        if (assertions) {
            gates.check(gates.and(listOf(store, occupied.last(), gates.not(shift))),
                "in '$where', map_lifecycles' function held more lifecycles than its outer-last queue (${function.capacity}) - a compiler bug")
            gates.check(gates.and(listOf(pop, gates.not(occupied[0]), gates.not(push))),
                "in '$where', map_lifecycles' function ended an output lifecycle before its input lifecycle ended, so the outer last is not yet known")
        }
        val outerLast = if (function.innerOut) gates.and(listOf(head, sources[function.outEnd])) else head
        return listOf(outerLast) + (if (function.readyValid) listOf(gates.not(occupied.last())) else emptyList())
    }

    // See ChannelBufferFunction. Returns `in_ready`, `out_valid`, then `out_data` bit by bit.
    private fun channelBuffer(gates: Gates, function: ChannelBufferFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val inValid = sources[0]
        val inData = sources.subList(1, 1 + width)
        val outReady = sources[1 + width]

        val (fullNext, full) = gates.register()
        val (dataNext, data) = gates.registers(width)
        val inReady = gates.or(listOf(gates.not(full), outReady))
        val take = gates.and(listOf(inValid, inReady))
        val leave = gates.and(listOf(full, outReady))
        gates.drive(fullNext, gates.or(listOf(take, gates.and(listOf(full, gates.not(leave))))))
        dataNext.indices.forEach { gates.drive(dataNext[it], gates.mux(take, data[it], inData[it])) }
        return listOf(inReady, full) + data
    }

    /*
     * See RamFifoFunction. `stored` counts the items written but not yet read out; `held` marks the memory's read
     * register as holding the head, the item offered. An item is read out (`fetch`) when there is one and the head is
     * empty or leaving, and the pointers wrap at the capacity. Returns `in_ready`, `out_valid` (held), the head's bits.
     */
    private fun ramFifo(gates: Gates, function: RamFifoFunction, sources: List<OutputWire>): List<OutputWire> {
        val width = function.width
        val capacity = function.capacity
        val inValid = sources[0]
        val inData = sources.subList(1, 1 + width)
        val outReady = sources[1 + width]
        val addressBits = function.addressBits
        val countBits = 32 - Integer.numberOfLeadingZeros(capacity)

        val (writeNext, write) = gates.registers(addressBits)
        val (readNext, read) = gates.registers(addressBits)
        val (storedNext, stored) = gates.registers(countBits)
        val (heldNext, held) = gates.register()

        val total = gates.add(stored, gates.widen(held, countBits))
        val inReady = gates.lessThan(total, gates.literal(countBits, capacity.toBigInteger()))
        val push = gates.and(listOf(inValid, inReady))
        val pop = gates.and(listOf(held, outReady))
        val nonEmpty = gates.not(gates.equal(stored, gates.literal(countBits, BigInteger.ZERO)))
        val fetch = gates.and(listOf(nonEmpty, gates.or(listOf(gates.not(held), pop))))

        fun advance(pointer: List<OutputWire>): List<OutputWire> {
            val wraps = gates.equal(pointer, gates.literal(addressBits, (capacity - 1).toBigInteger()))
            return gates.mux(wraps, gates.add(pointer, gates.literal(addressBits, BigInteger.ONE)), gates.literal(addressBits, BigInteger.ZERO))
        }
        writeNext.zip(gates.mux(push, write, advance(write))).forEach { (next, value) -> gates.drive(next, value) }
        readNext.zip(gates.mux(fetch, read, advance(read))).forEach { (next, value) -> gates.drive(next, value) }
        val one = gates.literal(countBits, BigInteger.ONE)
        val pushed = gates.mux(push, stored, gates.add(stored, one))
        storedNext.zip(gates.mux(fetch, pushed, gates.subtract(pushed, one))).forEach { (next, value) -> gates.drive(next, value) }
        gates.drive(heldNext, gates.or(listOf(fetch, gates.and(listOf(held, gates.not(pop))))))

        val head = gates.memory(MemoryFunction(width, capacity), listOf(push) + write + inData + listOf(fetch) + read)
        return listOf(inReady, held) + head
    }

    /*
     * See StageTrackerFunction. Returns `active_k`, in stage order. One register per stage after the first, so the
     * all-zero reset state is stage 0 (one-hot over the rest, with stage 0 active when none is set).
     */
    private fun stageTracker(
        gates: Gates,
        function: StageTrackerFunction,
        sources: List<OutputWire>,
        assertions: Boolean,
        where: String,
    ): List<OutputWire> {
        val fire = sources[0]
        val lasts = sources.drop(1)
        val stages = function.streamStages
        val enclosing = gates.or(lasts.take(function.depth))   // an enclosing lifecycle ends here
        val own = lasts.getOrNull(function.depth)              // the seq's own depth, if any stage is a stream

        val registers = (1 until stages.size).map { gates.register() }
        val later = registers.map { it.second }
        val active = listOf(if (later.isEmpty()) gates.constant(true) else gates.not(gates.or(later))) + later

        // Per stage: does it end on this beat, and does the seq end early with it?
        val ends = stages.map { isStream -> if (isStream) gates.or(listOfNotNull(enclosing, own)) else gates.constant(true) }
        val early = stages.mapIndexed { k, isStream ->
            when {
                k == stages.lastIndex -> gates.constant(false)
                isStream -> enclosing
                else -> gates.or(listOfNotNull(enclosing, own))
            }
        }

        registers.forEachIndexed { r, (next, current) ->
            val k = r + 1
            val arrives = gates.and(listOf(active[k - 1], ends[k - 1], gates.not(early[k - 1])))
            val stays = gates.and(listOf(active[k], gates.not(ends[k])))
            gates.drive(next, gates.mux(fire, current, gates.or(listOf(arrives, stays))))
        }

        if (assertions) {
            val cutShort = gates.or(stages.indices.map { gates.and(listOf(active[it], early[it])) })
            gates.check(gates.and(listOf(fire, cutShort)), "in '$where', a seq's lifecycle ended before its final stage (a runt)")
            if (own != null) {
                // An enclosing flag implies the seq's own: a stream stage cannot end without its own flag.
                val streamActive = gates.or(stages.indices.filter { stages[it] }.map { active[it] })
                gates.check(
                    gates.and(listOf(fire, streamActive, enclosing, gates.not(own))),
                    "in '$where', an enclosing lifecycle ended without the seq's stream stage ending (ill-formed flags)",
                )
            }
        }
        return active
    }

    /** Builds one-bit logic into a module, naming each new node after the primitive it replaces. */
    private class Gates(private val module: MutableModule, private val prefix: String, private val origin: Node? = null) {
        private var count = 0

        private fun node(function: PredefinedFunction, inputs: List<OutputWire>): PredefinedFunctionNode {
            val node = PredefinedFunctionNode(
                identifier = "$prefix\$${count++}",
                parentModule = module,
                inputWireVectorGroupsBuilder = { n -> function.inputs.map { it.toInputWireVectorGroup(n) } },
                outputWireVectorGroupsBuilder = { n -> function.outputs.map { it.toOutputWireVectorGroup(n) } },
                predefinedFunction = function,
            )
            node.origin = origin
            module.addBodyNode(node)
            node.inputWires().zip(inputs).forEach { (wire, source) -> module.connect(wire, source) }
            return node
        }

        fun constant(value: Boolean): OutputWire =
            node(LiteralFunction(1, if (value) BigInteger.ONE else BigInteger.ZERO), emptyList()).outputWires().single()

        fun not(a: OutputWire): OutputWire = node(LogicalNotFunction, listOf(a)).outputWires().single()

        fun and(terms: List<OutputWire>): OutputWire =
            terms.reduceOrNull { a, b -> node(LogicalAndFunction, listOf(a, b)).outputWires().single() } ?: constant(true)

        fun or(terms: List<OutputWire>): OutputWire =
            terms.reduceOrNull { a, b -> node(LogicalOrFunction, listOf(a, b)).outputWires().single() } ?: constant(false)

        /** A one-bit register (resetting to 0): its not-yet-driven input, and its output. */
        fun register(): Pair<InputWire, OutputWire> {
            val register = node(RegisterFunction(WireInterfaceStructure), emptyList())
            return register.inputWires().single() to register.outputWires().single()
        }

        /** `width` one-bit registers in one node (resetting to 0): their inputs and outputs, bit by bit. */
        fun registers(width: Int): Pair<List<InputWire>, List<OutputWire>> {
            val register = node(RegisterFunction(VectorInterfaceStructure(WireInterfaceStructure, width)), emptyList())
            return register.inputWires() to register.outputWires()
        }

        /** `selector ? whenTrue : whenFalse`, one bit. */
        fun mux(selector: OutputWire, whenFalse: OutputWire, whenTrue: OutputWire): OutputWire =
            node(MuxFunction(WireInterfaceStructure, 2, 1), listOf(selector, whenFalse, whenTrue)).outputWires().single()

        fun drive(input: InputWire, source: OutputWire) = module.connect(input, source)

        // Words, least significant bit first, for RamFifoFunction's pointers and count.

        fun literal(width: Int, value: BigInteger): List<OutputWire> = node(LiteralFunction(width, value), emptyList()).outputWires()

        /** [bit] as the low bit of a [width]-bit word. */
        fun widen(bit: OutputWire, width: Int): List<OutputWire> = listOf(bit) + (if (width > 1) literal(width - 1, BigInteger.ZERO) else emptyList())

        fun add(a: List<OutputWire>, b: List<OutputWire>): List<OutputWire> = node(AdditionFunction(a.size), a + b).outputWires()

        fun subtract(a: List<OutputWire>, b: List<OutputWire>): List<OutputWire> = node(SubtractionFunction(a.size), a + b).outputWires()

        fun equal(a: List<OutputWire>, b: List<OutputWire>): OutputWire = node(EqualsFunction(a.size), a + b).outputWires().single()

        fun lessThan(a: List<OutputWire>, b: List<OutputWire>): OutputWire = node(LessThanFunction(a.size), a + b).outputWires().single()

        /** `selector ? whenTrue : whenFalse`, a word. */
        fun mux(selector: OutputWire, whenFalse: List<OutputWire>, whenTrue: List<OutputWire>): List<OutputWire> =
            node(MuxFunction(VectorInterfaceStructure(WireInterfaceStructure, whenFalse.size), 2, 1), listOf(selector) + whenFalse + whenTrue).outputWires()

        fun memory(function: MemoryFunction, inputs: List<OutputWire>): List<OutputWire> = node(function, inputs).outputWires()

        /** A simulation-time check: the simulator stops with `message` if `violated` is high at a clock edge. */
        fun check(violated: OutputWire, message: String) {
            node(SimulationAssertFunction(message), listOf(violated))
        }

        /** `source` delayed by `depth` cycles (shifting only while [holdUnless], if given, is high); depth 0 is the wire. */
        fun delay(source: OutputWire, depth: Int, holdUnless: OutputWire? = null): OutputWire = (1..depth).fold(source) { previous, _ ->
            val (next, current) = register()
            drive(next, holdUnless?.let { mux(it, current, previous) } ?: previous)
            current
        }
    }
}
