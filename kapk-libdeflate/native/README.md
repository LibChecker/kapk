# Private raw DEFLATE decoder

`prepare.py` verifies the SHA-256 of the upstream libdeflate 1.27 source
archive, unpacks it under the module's build directory and applies
`progress.patch` to that copy. The original file headers remain intact.
The [license](../src/commonMain/resources/META-INF/LICENSE-libdeflate)
travels with the binary distributions. Only the decompressor and the x86
feature detector are compiled. No upstream shared library is required.

The patch bounds each fast loop by reducing both stop pointers. The
original safety margins and the checked-to-unchecked distance transition
still apply. A callback checks cancellation between slices, in the slow
path, at stored blocks and at least every 128 blocks even with no output.
The fast loop itself has no additional per-symbol branch. The target is
64 KiB between checks, with bounded bit-buffer and block-header lookahead.
It is a byte interval, not a wall-clock deadline.

The adapter also rejects reserved length and distance codes, invalid
dynamic symbol counts, missing end-of-block symbols and unassigned
codewords. These checks align malformed-input handling with zlib.

The caller owns both arrays. We never write past the declared length.
Invalid and cancelled streams return the complement of the number of
logical output bytes, including one probe byte on overflow. Output from
failed reads is never delivered. A successful short stream returns the real
length so the ZIP layer can reject it. As with the default adapters, only
the first raw stream is consumed. ZIP size and CRC verification stay in kapk.

Run `kapk-libdeflate/native/check.sh` with Python 3.12+, Git, Clang and
the zlib headers to test the patched code with ASan and UBSan. When
updating the upstream pin, review the loop bounds, every early return,
the size of the decoder and the attribution for each included file.
