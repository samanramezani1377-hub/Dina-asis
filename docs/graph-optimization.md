# Generic ggml Graph Optimization (llama.cpp v1.1.1)

This branch experiments with graph-level CPU optimization without compiling for a
specific CPU vendor or instruction-set extension. It is intentionally conservative:
a fused path is selected only when the graph pattern, tensor types, shape, and
contiguity constraints match exactly. Every other case falls back to upstream ggml
operators.

## Implemented in this branch

### 1. Per-graph fusion preflight

The pinned `ggml_cplan` carries a compact byte-per-node fusion map in the graph
work buffer. The map is prepared once in `ggml_graph_compute()`, before worker
threads start. Worker threads consume the map rather than repeating
`ggml_can_fuse()` and tensor-layout checks for every node.

The plan storage is included in `ggml_cplan.work_size`, so callers using
`ggml_graph_plan()` / `ggml_graph_compute()` and
`ggml_graph_compute_with_ctx()` continue to allocate it through the existing
work-buffer contract.

### 2. RMS_NORM + MUL

The pinned upstream release already contains a fused F32 kernel for this pattern.
This branch moves pattern eligibility checks into graph preflight and schedules
the existing fused kernel from the precomputed plan. Unsupported layouts/types
continue through the normal operators.

### 3. SILU + MUL

This branch adds a generic CPU F32 fused kernel for:

`dst = silu(x) * y`

The matcher only selects it when:
- the graph contains adjacent SILU then MUL nodes;
- the intermediate SILU result is eligible for fusion according to
  `ggml_can_fuse()`;
- the source, other MUL input, and destination are F32;
- all three tensors have identical shapes and contiguous layouts.

This fuses the activation/multiply tail commonly used by SwiGLU-style FFN blocks.
The two weight matrix multiplications (Gate and Up) are deliberately not fused:
their quantized weight layouts and matmul dispatch are not interchangeable with
an elementwise kernel.

## Existing upstream graph/memory behavior retained

- Graph construction already includes only nodes reachable from requested outputs;
  this is the normal dead-node exclusion path. This patch does not add a second,
  potentially unsafe graph-pruning pass.
- ggml's graph allocator and backend scheduler already manage tensor buffer
  placement and reuse. This branch does not replace those allocators.
- Attention fusion remains delegated to upstream Flash Attention / backend
  implementations. Reimplementing it in the generic CPU executor would duplicate
  substantial numerically sensitive code and would not be a portable improvement.
- No speculative decoding or device-specific CPU flags are added.

## Configuration and fallback

- CMake option: `AI_CHAT_GRAPH_OPTIMIZATION=ON` (default).
- Disable the graph patch at configure time with
  `-DAI_CHAT_GRAPH_OPTIMIZATION=OFF`.
- Existing runtime escape hatch remains available:
  `GGML_CPU_DISABLE_FUSION=1`.
- The fused paths are limited to F32 contiguous tensors; all other cases use the
  original upstream operators.

## Validation protocol

Build and unit tests must pass before performance claims are made. Then compare
the same GGUF, prompt, context, batch/ubatch, thread count, and thermal state with
the graph option enabled and disabled. Run multiple repetitions and report median
Prefill, Decode, Tokens/s, peak RSS, and total wall time. Also compare output
tokens / logits within an agreed numerical tolerance. A successful Android CI
build validates compilation and packaging, not runtime speedup.

## Not yet implemented

The following are intentionally not claimed as completed by this patch:
- RMS_NORM + MUL + ADD residual fusion;
- combined Gate/Up matrix multiplication;
- generic multi-op elementwise fusion beyond SILU + MUL;
- a new generic Flash Attention implementation.

They require separate kernels and backend-aware correctness/performance tests. They
should only be added after graph traces show that the pattern occurs frequently in
the target model and profiling shows that the intermediate memory traffic is a
material bottleneck.
