# Outside IDN fixtures

Bytes that other people's IDN software and hardware sent, for
`test/laser_show/idn/reference_test.clj` (`laser-show.idn.reference-test`,
plans/2026-12-01-agent-practices-review/07-differential-testing.md §5.1). They
check our decoders, and the encoder's choices where it sends the same format,
against something that doesn't share our reading of the specs.

This folder is on no classpath (see `test-resources/addons/README.md`). Tests
open the files by path from the repository root.

**These files and the literals in `laser-show.idn.reference-test` come from
outside this repo. Don't edit, regenerate or loosen them to make a test pass;
stop and report the mismatch.** A commit that adds or changes a file here or
`reference_test.clj` carries an `Oracle-change: <reason>` trailer. The test
checks every file against the SHA-256 below and fails on a file that isn't
listed.

## Files

Each file is one UDP payload exactly as it crossed the wire: the 4-octet
IDN-Hello header, then the message. Frame numbers are Wireshark's; a datagram
that IP split in two is the frame that completes it, reassembled. Page numbers
are the document's (Source, below).

| File | Octets | Trace, frame | What it holds | SHA-256 |
|---|---|---|---|---|
| `discrete-mode-121.bin` | 2864 | `IDN-laser-discrete-mode.pcapng`, frame 121 (IP fragments in 120, 121) | A frame with its channel configuration: command 0x40, sequence 270; total size 2860, CNL 0xC0 (configuration, channel 0), chunk type 0x02, timestamp 198 175 654 µs; SCWC 4, CFL 0x01 (Routing), service ID 1, service mode 0x02; tags X P Y P R G B VOID; chunk flags 0x00, duration 13 433 µs; 404 samples of 7 octets. Pages 6-7 show its configuration, dictionary and first ten samples | `125831b32f6e7b30f896549c3fc159e9b146c20f518001791a6ce081798e008a` |
| `discrete-mode-123.bin` | 2844 | same trace, frame 123 (122, 123) | The next frame, without a configuration: sequence 271, total size 2840, CNL 0x80, timestamp 198 276 634, 404 samples | `858c5ba53aef40ba6ef89d5f941fbbe154cc69953c41439890f3c9205f70865e` |
| `discrete-mode-125.bin` | 2844 | same trace, frame 125 (124, 125) | Sequence 272, timestamp 198 376 947, no configuration | `3d8d090c14a065b8845701e163e59f3fc2752687d85024b85182696168be44ab` |
| `discrete-mode-127.bin` | 2864 | same trace, frame 127 (126, 127) | With the configuration again, 301 680 µs after frame 121: sequence 273, total size 2860, timestamp 198 477 334. Page 6 shows its headers | `1930c758e91e7fcbc275bda76a03b30d2ab85b14c40e0050a21abc2c609ff2b8` |
| `scan-single-9.bin` | 44 | `IDN-scan-single-service-units.pcapng`, frame 9 | Scan response from 10.6.8.95: command 0x11, struct size 40, protocol version 0x01, status 0x01 (RT), unit ID 07 01 00 04 A3 93 DB FB and eight zero octets, host name `Graphics1` and eleven zero octets. Page 8 | `b609378cd8125ef055666fd3442fcddaa300e9b0132247a68917f74b9b93b3e3` |
| `scan-single-54.bin` | 32 | same trace, frame 54 | Service map response from 10.6.8.99 (`Center`): command 0x13, struct size 4, entry size 24, no relays, one service: ID 1, type 0x80, flags 0x00, relay 0, name `Center`. Page 9 | `39150589f38936efacd4563f727a8dd23d0d055c223e44a6b29115bcffc33a10` |
| `scan-multiple-17.bin` | 248 | `IDN-scan-multiple-service-units.pcapng`, frame 17 | Service map response from 10.6.8.21: no relays, ten services, IDs 1-10, type 0x01, names `Left 3`, `Left 2`, `Left 1`, `Center`, `Right 1`, `Right 2`, `Right 3`, `Graphic 1 (Graphic)`, `Graphic 2 (Graphic)`, `Graphic 3 (Graphic)`. Page 10 | `43c636ca029c88ccc386355241af90f7906d137444a0bcb6f3b2eab0e5b938d0` |

## Source and licence

- **The document:** Matthias Frank (Laser & Light Lab, University of Bonn),
  "Understanding ILDA Digital Network (IDN): Looking at Wireshark Traces",
  version of 2021-05-26,
  https://ilda.com/resources/Tech/IDN/Understanding-IDN_Wireshark-Traces_v2021-05-26.pdf
  (1 357 888 octets, SHA-256
  `35264e6ccc98a96a2d063e2dce144f922c216c55ccca771b7903816ef64f29c0`). Its §4
  reference [IDN-Wireshark-Traces] is the share below.
- **The traces:** fetched 2026-12-01 from https://uni-bonn.sciebo.de/s/H7w83cHzxYfRyy1
  (each file at `https://uni-bonn.sciebo.de/public.php/dav/files/H7w83cHzxYfRyy1/<name>`,
  dated 2021-05-26 there):

  | Trace | Octets | SHA-256 |
  |---|---|---|
  | `IDN-laser-discrete-mode.pcapng` | 573 764 | `5eff2b2483dd196dde0752500688ddb2257fded9e74aee3cb30901b51dd5adf4` |
  | `IDN-scan-single-service-units.pcapng` | 27 080 | `1011dba8cb96f1fc6082903c59d24d1ac8eaa2b8b36e6a279fa2375d78774370` |
  | `IDN-scan-multiple-service-units.pcapng` | 8 792 | `f725cd2c5c1af21440705365aa17d5dc506ec1728f44bab37500da87b8c958c6` |

- **Licence: none stated.** Neither the document nor the share gives one. So,
  as decided in Q7 (plans/2026-12-01-agent-practices-review/00-overview.md),
  only these short extracts are committed (7 of the three traces' 592 UDP
  datagrams, 11 740 octets) with this citation, and the traces themselves are
  not. Ask laser-light-lab@uni-bonn.de before adding more.

The specs the test cites are `docs/ILDA-IDN-Stream-rev002.pdf` and
`docs/IDN-Hello-2022-03-27-draft.pdf`. Its literal words are also checked
against Wireshark's IDN dissector, `epan/dissectors/packet-idn.c` at
`ae9af7ffd9af7b86aeaf10202c72e943fd9cc64f`
(https://gitlab.com/wireshark/wireshark, GPL-2.0-or-later; cited, nothing
copied).

## How they were cut

A short Python script read each pcapng (Enhanced Packet Blocks, Ethernet),
reassembled the IPv4 fragments and wrote out the UDP payload of the frame that
completes each datagram. The bytes agree with the document: frame 121's first
ten samples are the table on page 7, and the hex dump on page 7 (from offset
0x60 of the reassembled datagram, UDP header included) is octets 88-143 of
`discrete-mode-121.bin`.
