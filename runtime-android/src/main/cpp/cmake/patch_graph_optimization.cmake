# Patch the pinned llama.cpp CPU graph executor with a small, generic fusion planner.
# The planner is intentionally conservative: it only schedules fused kernels that
# already exist and have validated type/shape constraints in the pinned upstream code.
set(_ggml_cpu_header "${llama_cpp_SOURCE_DIR}/ggml/include/ggml-cpu.h")
set(_ggml_cpu_source "${llama_cpp_SOURCE_DIR}/ggml/src/ggml-cpu/ggml-cpu.c")

if (NOT EXISTS "${_ggml_cpu_header}" OR NOT EXISTS "${_ggml_cpu_source}")
    message(FATAL_ERROR "Graph optimization patch: pinned ggml CPU sources were not found")
endif()

file(READ "${_ggml_cpu_header}" _header)
if (NOT _header MATCHES "fusion_plan_offset")
    set(_header_anchor "        bool use_ref;")
    set(_header_replacement "        bool use_ref;\n\n        // Per-graph CPU fusion decisions prepared once before worker execution.\n        size_t fusion_plan_offset;\n        size_t fusion_plan_size;")
    string(FIND "${_header}" "${_header_anchor}" _header_pos)
    if (_header_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: ggml_cplan header anchor not found")
    endif()
    string(REPLACE "${_header_anchor}" "${_header_replacement}" _header "${_header}")
    file(WRITE "${_ggml_cpu_header}" "${_header}")
endif()

file(READ "${_ggml_cpu_source}" _source)

# Add a generic F32 SiLU + MUL fused kernel. This covers the elementwise
# activation/multiply tail of SwiGLU-style FFN blocks; matrix products remain separate.
set(_ggml_ops_header "${llama_cpp_SOURCE_DIR}/ggml/src/ggml-cpu/ops.h")
set(_ggml_ops_source "${llama_cpp_SOURCE_DIR}/ggml/src/ggml-cpu/ops.cpp")
file(READ "${_ggml_ops_header}" _ops_header)
if (NOT _ops_header MATCHES "ggml_compute_forward_silu_mul_fused")
    set(_ops_header_anchor "void ggml_compute_forward_rms_norm_mul_fused(const struct ggml_compute_params * params, struct ggml_tensor * dst_rms_norm, struct ggml_tensor * dst_mul);")
    set(_ops_header_replacement "${_ops_header_anchor}\nvoid ggml_compute_forward_silu_mul_fused(const struct ggml_compute_params * params, struct ggml_tensor * dst_silu, struct ggml_tensor * dst_mul);")
    string(FIND "${_ops_header}" "${_ops_header_anchor}" _ops_header_pos)
    if (_ops_header_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: ops.h fused-kernel declaration anchor not found")
    endif()
    string(REPLACE "${_ops_header_anchor}" "${_ops_header_replacement}" _ops_header "${_ops_header}")
    file(WRITE "${_ggml_ops_header}" "${_ops_header}")

    file(READ "${_ggml_ops_source}" _ops_source)
    if (NOT _ops_source MATCHES "#include <climits>")
        string(REPLACE "#include <cmath>" "#include <cmath>\n#include <climits>" _ops_source "${_ops_source}")
    endif()
    set(_silu_anchor "// ggml_compute_forward_leaky_relu")
    set(_silu_kernel [=[
 // Fused SiLU + MUL: dst = silu(silu_input) * mul_input.
 // Restrict to contiguous F32 tensors with identical shapes; all other cases
 // use the upstream reference operations.
void ggml_compute_forward_silu_mul_fused(
        const ggml_compute_params * params,
        ggml_tensor * dst_silu,
        ggml_tensor * dst_mul) {
    GGML_ASSERT(dst_silu != nullptr && dst_mul != nullptr);
    GGML_ASSERT(dst_mul->src[0] == dst_silu || dst_mul->src[1] == dst_silu);
    const ggml_tensor * silu_src = dst_silu->src[0];
    const ggml_tensor * mul_src = (dst_mul->src[0] == dst_silu) ? dst_mul->src[1] : dst_mul->src[0];
    GGML_ASSERT(silu_src->type == GGML_TYPE_F32);
    GGML_ASSERT(mul_src->type == GGML_TYPE_F32 && dst_mul->type == GGML_TYPE_F32);
    GGML_ASSERT(ggml_are_same_shape(silu_src, mul_src));
    GGML_ASSERT(ggml_are_same_shape(silu_src, dst_mul));
    GGML_ASSERT(ggml_is_contiguous(silu_src) && ggml_is_contiguous(mul_src) && ggml_is_contiguous(dst_mul));

    const int64_t n = ggml_nelements(silu_src);
    const int64_t chunk_size = (n + params->nth - 1) / params->nth;
    const int64_t i0 = chunk_size * params->ith;
    const int64_t i1 = std::min(i0 + chunk_size, n);
    const float * x = (const float *) silu_src->data;
    const float * y = (const float *) mul_src->data;
    float * out = (float *) dst_mul->data;
    for (int64_t i = i0; i < i1; ) {
        const int count = (int) std::min<int64_t>(i1 - i, INT_MAX);
        ggml_vec_silu_f32(count, out + i, x + i);
        ggml_vec_mul_f32(count, out + i, out + i, y + i);
        i += count;
    }
}

]=])
    string(FIND "${_ops_source}" "${_silu_anchor}" _silu_pos)
    if (_silu_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: SiLU insertion anchor not found")
    endif()
    string(REPLACE "${_silu_anchor}" "${_silu_kernel}\n${_silu_anchor}" _ops_source "${_ops_source}")
    file(WRITE "${_ggml_ops_source}" "${_ops_source}")
endif()

# Move the fusion-disable flag and the conservative pattern matcher ahead of graph planning.
if (NOT _source MATCHES "ggml_cpu_fusion_skip_count")
    set(_plan_anchor "struct ggml_cplan ggml_graph_plan(")
    set(_plan_insert [=[
static bool ggml_cpu_disable_fusion = false;  // initialized once in ggml_cpu_init(), read-only afterwards

// Decide whether a node can use an already implemented fused CPU kernel.
// Keep this matcher conservative: unsupported types/layouts always use normal ops.
static int ggml_cpu_fusion_skip_count(
        const struct ggml_cgraph * cgraph,
        const int node_n,
        const struct ggml_cplan * cplan) {
    if (ggml_cpu_disable_fusion || cplan->use_ref) {
        return 0;
    }

    struct ggml_tensor * node = cgraph->nodes[node_n];
    if (node->op == GGML_OP_RMS_NORM && node_n + 1 < cgraph->n_nodes) {
        const enum ggml_op fuse_ops[] = { GGML_OP_RMS_NORM, GGML_OP_MUL };
        if (ggml_can_fuse(cgraph, node_n, fuse_ops, 2)) {
            struct ggml_tensor * mul_node = cgraph->nodes[node_n + 1];
            const struct ggml_tensor * mul_w = (mul_node->src[0] == node)
                ? mul_node->src[1] : mul_node->src[0];
            if (node->src[0]->type == GGML_TYPE_F32 &&
                mul_node->type == GGML_TYPE_F32 &&
                mul_w->type == GGML_TYPE_F32 &&
                mul_w->ne[0] == node->ne[0] &&
                mul_w->nb[0] == sizeof(float)) {
                return 1;
            }
        }
    }

    if (node->op == GGML_OP_UNARY && ggml_get_unary_op(node) == GGML_UNARY_OP_SILU && node_n + 1 < cgraph->n_nodes) {
        const enum ggml_op fuse_ops[] = { GGML_OP_UNARY, GGML_OP_MUL };
        if (ggml_can_fuse(cgraph, node_n, fuse_ops, 2)) {
            struct ggml_tensor * mul_node = cgraph->nodes[node_n + 1];
            const struct ggml_tensor * mul_src = (mul_node->src[0] == node)
                ? mul_node->src[1] : mul_node->src[0];
            const struct ggml_tensor * silu_src = node->src[0];
            if (silu_src->type == GGML_TYPE_F32 &&
                mul_src->type == GGML_TYPE_F32 &&
                mul_node->type == GGML_TYPE_F32 &&
                ggml_are_same_shape(silu_src, mul_src) &&
                ggml_are_same_shape(silu_src, mul_node) &&
                ggml_is_contiguous(silu_src) &&
                ggml_is_contiguous(mul_src) &&
                ggml_is_contiguous(mul_node)) {
                return 1;
            }
        }
    }

    return 0;
}

]=])
    string(FIND "${_source}" "${_plan_anchor}" _plan_pos)
    if (_plan_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: ggml_graph_plan anchor not found")
    endif()
    string(REPLACE "${_plan_anchor}" "${_plan_insert}\n${_plan_anchor}" _source "${_source}")
endif()

# Reserve a tiny byte-per-node fusion plan in the caller-provided graph work buffer.
if (NOT _source MATCHES "fusion_plan_offset = GGML_PAD")
    set(_work_anchor [=[    if (work_size > 0) {
        work_size += CACHE_LINE_SIZE*(n_threads);
    }

    cplan.threadpool = threadpool;]=])
    set(_work_replacement [=[    if (work_size > 0) {
        work_size += CACHE_LINE_SIZE*(n_threads);
    }

    // Store one precomputed fusion decision per graph node in the graph work buffer.
    // This avoids repeating graph-pattern checks in every worker thread.
    const size_t fusion_plan_offset = GGML_PAD(work_size, CACHE_LINE_SIZE);
    const size_t fusion_plan_size = (size_t) cgraph->n_nodes;
    if (fusion_plan_size > 0) {
        work_size = fusion_plan_offset + fusion_plan_size;
    }

    cplan.threadpool = threadpool;]=])
    string(FIND "${_source}" "${_work_anchor}" _work_pos)
    if (_work_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: graph work-size anchor not found")
    endif()
    string(REPLACE "${_work_anchor}" "${_work_replacement}" _source "${_source}")
    set(_plan_fields_anchor "    cplan.work_data  = NULL;")
    set(_plan_fields_replacement "    cplan.work_data  = NULL;\n    cplan.fusion_plan_offset = fusion_plan_offset;\n    cplan.fusion_plan_size = fusion_plan_size;")
    string(REPLACE "${_plan_fields_anchor}" "${_plan_fields_replacement}" _source "${_source}")
endif()

# Replace runtime pattern matching with execution of the precomputed decision.
if (NOT _source MATCHES "planned_skip <= 0")
    set(_old_fuse [=[// Try to fuse the current node with subsequent nodes for better performance.
// Returns the number of nodes skipped by fusion (>=1), or 0 if no fusion was applied.
static bool ggml_cpu_disable_fusion = false;  // initialized once in ggml_cpu_init(), read-only afterwards

static int ggml_cpu_try_fuse_ops(
        const struct ggml_cgraph * cgraph,
        const int node_n,
        const struct ggml_compute_params * params,
        const struct ggml_cplan * cplan) {

    if (ggml_cpu_disable_fusion || cplan->use_ref) {
        return 0;
    }

    struct ggml_tensor * node = cgraph->nodes[node_n];

    if (node->op == GGML_OP_RMS_NORM) {
        // RMS_NORM + MUL fusion
        const enum ggml_op fuse_ops[] = { GGML_OP_RMS_NORM, GGML_OP_MUL };
        if (ggml_can_fuse(cgraph, node_n, fuse_ops, 2)) {
            struct ggml_tensor * mul_node = cgraph->nodes[node_n + 1];
            const struct ggml_tensor * mul_w = (mul_node->src[0] == node)
                ? mul_node->src[1] : mul_node->src[0];
            if (node->src[0]->type  == GGML_TYPE_F32 &&
                mul_node->type      == GGML_TYPE_F32 &&
                mul_w->type         == GGML_TYPE_F32 &&
                mul_w->ne[0]        == node->ne[0]   &&
                mul_w->nb[0]        == sizeof(float)) {

                ggml_compute_forward_rms_norm_mul_fused(params, node, mul_node);
                return 1;
            }
        }
    }

    return 0;
}]=])
    set(_new_fuse [=[// Execute a fusion selected once by the graph preflight planner.
static int ggml_cpu_try_fuse_ops(
        const struct ggml_cgraph * cgraph,
        const int node_n,
        const struct ggml_compute_params * params,
        const int planned_skip) {
    if (planned_skip <= 0) {
        return 0;
    }

    struct ggml_tensor * node = cgraph->nodes[node_n];
    if (node->op == GGML_OP_RMS_NORM && planned_skip == 1) {
        struct ggml_tensor * mul_node = cgraph->nodes[node_n + 1];
        ggml_compute_forward_rms_norm_mul_fused(params, node, mul_node);
        return 1;
    }
    if (node->op == GGML_OP_UNARY && ggml_get_unary_op(node) == GGML_UNARY_OP_SILU && planned_skip == 1) {
        struct ggml_tensor * mul_node = cgraph->nodes[node_n + 1];
        ggml_compute_forward_silu_mul_fused(params, node, mul_node);
        return 1;
    }

    return 0;
}]=])
    string(FIND "${_source}" "${_old_fuse}" _fuse_pos)
    if (_fuse_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: original CPU fusion function did not match pinned source")
    endif()
    string(REPLACE "${_old_fuse}" "${_new_fuse}" _source "${_source}")
endif()

# Build the fusion plan once per graph invocation, before any worker thread starts.
if (NOT _source MATCHES "AI_CHAT_GRAPH_PLAN_PREPARED")
    set(_compute_anchor [=[    GGML_ASSERT(cplan);
    GGML_ASSERT(cplan->n_threads > 0);
    GGML_ASSERT(cplan->work_size == 0 || cplan->work_data != NULL);

    int n_threads]=])
    set(_compute_replacement [=[    GGML_ASSERT(cplan);
    GGML_ASSERT(cplan->n_threads > 0);
    GGML_ASSERT(cplan->work_size == 0 || cplan->work_data != NULL);

    // AI_CHAT_GRAPH_PLAN_PREPARED: construct the immutable per-invocation fusion map.
    uint8_t * fusion_plan = NULL;
    int fusion_candidates = 0;
    int fusion_nodes_skipped = 0;
    if (cplan->fusion_plan_size == (size_t) cgraph->n_nodes &&
        cplan->fusion_plan_size > 0 && cplan->work_data &&
        cplan->fusion_plan_offset <= cplan->work_size &&
        cplan->fusion_plan_size <= cplan->work_size - cplan->fusion_plan_offset) {
        fusion_plan = cplan->work_data + cplan->fusion_plan_offset;
        memset(fusion_plan, 0, cplan->fusion_plan_size);
        for (int i = 0; i < cgraph->n_nodes; ++i) {
            const struct ggml_tensor * node = cgraph->nodes[i];
            if (ggml_op_is_empty(node->op) || (node->flags & GGML_TENSOR_FLAG_COMPUTE) == 0) {
                continue;
            }
            const int skip = ggml_cpu_fusion_skip_count(cgraph, i, cplan);
            if (skip > 0) {
                fusion_plan[i] = (uint8_t) skip;
                ++fusion_candidates;
                fusion_nodes_skipped += skip;
                i += skip;
            }
        }
    }

    const char * graph_opt_trace = getenv("GGML_CPU_GRAPH_OPT_TRACE");
    if (graph_opt_trace && atoi(graph_opt_trace) == 1) {
        GGML_LOG_INFO("ggml_cpu: graph-opt nodes=%d fused_patterns=%d skipped_nodes=%d\n",
            cgraph->n_nodes, fusion_candidates, fusion_nodes_skipped);
    }

    int n_threads]=])
    string(FIND "${_source}" "${_compute_anchor}" _compute_pos)
    if (_compute_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: ggml_graph_compute preflight anchor not found")
    endif()
    string(REPLACE "${_compute_anchor}" "${_compute_replacement}" _source "${_source}")
endif()

# Worker threads now consume the precomputed byte map; retain a conservative fallback
# for callers that construct a legacy/manual ggml_cplan.
if (NOT _source MATCHES "Consume the precomputed fusion decision")
    set(_call_anchor [=[        // TODO: move fused-op detection into ggml_graph_plan so fusion decisions are made once at planning time
        // Try fused ops, fall back to normal compute
        const int n_fused = ggml_cpu_try_fuse_ops(cgraph, node_n, &params, cplan);]=])
    set(_call_replacement [=[        // Consume the precomputed fusion decision. Legacy/manual plans fall back safely.
        const int planned_skip = (cplan->fusion_plan_size == (size_t) cgraph->n_nodes &&
            cplan->work_data && cplan->fusion_plan_offset <= cplan->work_size &&
            cplan->fusion_plan_size <= cplan->work_size - cplan->fusion_plan_offset)
            ? cplan->work_data[cplan->fusion_plan_offset + node_n]
            : ggml_cpu_fusion_skip_count(cgraph, node_n, cplan);
        const int n_fused = ggml_cpu_try_fuse_ops(cgraph, node_n, &params, planned_skip);]=])
    string(FIND "${_source}" "${_call_anchor}" _call_pos)
    if (_call_pos EQUAL -1)
        message(FATAL_ERROR "Graph optimization patch: CPU worker fusion call anchor not found")
    endif()
    string(REPLACE "${_call_anchor}" "${_call_replacement}" _source "${_source}")
endif()

file(WRITE "${_ggml_cpu_source}" "${_source}")
message(STATUS "AI_CHAT_GRAPH_OPTIMIZATION enabled: precomputed conservative CPU fusion plan")
