# Third-Party Licenses and Upstream Source Manifest

This repository (`rxlib`, licensed under Apache License 2.0) incorporates or adapts source code from the pinned third-party open-source projects listed below. Each incorporated or adapted source file retains its upstream copyright notice, license attribution, pinned upstream commit SHA, and a summary of local modifications.

## Selected Upstream Sources

| Upstream Project | Pinned Commit | License | Scope in `rxlib` | Target Package / Files |
| --- | --- | --- | --- | --- |
| [skywind3000/kcp](https://github.com/skywind3000/kcp/tree/b1a7a2101dcbb96017681a500d6b82bbe5a88766) | `b1a7a2101dcbb96017681a500d6b82bbe5a88766` | MIT | Direct Java 8 port of `ikcp.h` / `ikcp.c` ARQ core, intrusive doubly-linked segment queues, and `IKCPOPS` pluggable congestion control hooks, adapted to Netty `ByteBuf` and `Recycler`. | `org.rx.net.transport.core.internal.vendor.kcp` |
| [Backblaze/JavaReedSolomon](https://github.com/Backblaze/JavaReedSolomon/tree/d3c481dc69471e0c47ff6f67f33d53bde941675e) | `d3c481dc69471e0c47ff6f67f33d53bde941675e` | MIT | Minimal vendored GF(256) arithmetic, matrix inversion, table coding loops, and Reed-Solomon codec (`Galois`, `Matrix`, `CodingLoop`, `CodingLoopBase`, `InputOutputByteTableCodingLoop`, `OutputInputByteTableCodingLoop`, `ReedSolomon`), extended with `decodeMissingDataOnly` and bounded instance caching. | `org.rx.net.transport.core.internal.vendor.rs` |
| [wangyu-/UDPspeeder](https://github.com/wangyu-/UDPspeeder/tree/2e39fbc94ec1f54f899801e60d5196c41bc6fa98) | `2e39fbc94ec1f54f899801e60d5196c41bc6fa98` | MIT | Mode-1 systematic FEC grouping, deadline flush, fine-grained partial-group redundancy, and fast-send/fast-decode receiver logic adapted from `fec_manager.h` / `fec_manager.cpp` and `delay_manager.h` / `delay_manager.cpp`. | `org.rx.net.transport.core.fec` |

## Excluded Candidates and Transitive Components

During the file-by-file license and dependency audit (2026-12-01), the following upstream components were explicitly **excluded**:

- **`l42111996/java-Kcp` (`de301ffb7068118e6fe386ed84a9a2b33ab37ef9`, Apache-2.0)**: Rejected in favor of a direct Java 8 port from MIT `skywind3000/kcp@b1a7a210`. Audit found `kcp-base/src/main/java/internal/ReItrLinkedList.java` derives from OpenJDK `java.util.LinkedList` without preserved OpenJDK license headers, `internal/CodecOutputList.java` copies Netty internals, and `Kcp.java` lacks the upstream `IKCPOPS` pluggable congestion-control callbacks while allocating `LinkedList` node wrappers.
- **`wangyu-/UDPspeeder` transitive subdirectories**:
  - `libev/` (BSD / GPLv2 dual-licensed) — NOT used.
  - `crc32/` (zlib-licensed) — NOT used.
  - `lib/fec.cpp`, `lib/fec.h`, `lib/rs.cpp`, `lib/rs.h` — NOT used (RS math uses MIT `Backblaze/JavaReedSolomon` exclusively to avoid duplicate RS implementations).
  - Tunnel CLI, encryption, packet fragmentation, and process orchestration — NOT used.

---

## Full License Texts

### 1. skywind3000/kcp (MIT License)

```text
MIT License

Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### 2. Backblaze/JavaReedSolomon (MIT License)

```text
The MIT License (MIT)

Copyright (c) 2015 Backblaze

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### 3. wangyu-/UDPspeeder (MIT License)

```text
MIT License

Copyright (c) 2017 Yu Wang (wangyucn at gmail.com)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
