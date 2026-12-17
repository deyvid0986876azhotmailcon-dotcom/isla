// SPDX-License-Identifier: GPL-3.0-or-later

// AppleKeyStore reference-key (selector 43 / 0x2b) stand-in for a device with no passcode
// set. Handles DER-encoded ref-key operations (create, encrypt, decrypt, wrap, unwrap,
// create-and-encrypt, create-and-wrap, delete) while refusing passcode/biometry/user-presence
// ACL constraints and passcode-only protection classes.
//
// Interface provenance: selector 43 ("o"/"bc"/"kt"/"kv"/"id"/"rk"/"ed"/"d" DER layout and
// 32 KiB OOL replies) follows observed iOS 27.2.1 (24B156) libaks / securityd IOKit calls;
// AKS error codes, key classes, ACL operation keys, and 0x01 boolean encoding follow Apple's
// open-source Security (SecKeybagSupport.c, SecDbKeychainItemV7.m, SecAccessControl.m,
// der_boolean.c).
//
// Separated from kernel/iokit.cpp so the DER codec and policy rules can be unit-tested
// standalone (tests/host/akstest.cpp).
#pragma once
#include <sys/random.h>

#include <algorithm>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace idroid::aks {

// AppleKeyStore / IOKit return codes (verified against securityd's error mapping).
constexpr int32_t kReturnSuccess = 0;
constexpr int32_t kReturnError = static_cast<int32_t>(0xe00002bc);
constexpr int32_t kReturnBadArgument = static_cast<int32_t>(0xe00002c2);
constexpr int32_t kReturnUnsupported = static_cast<int32_t>(0xe00002c7);
constexpr int32_t kReturnNotFound = static_cast<int32_t>(0xe00002f0);
constexpr int32_t kReturnPolicyError = static_cast<int32_t>(0xe007c008);
constexpr int32_t kReturnPolicyInvalid = static_cast<int32_t>(0xe007c009);
constexpr int32_t kReturnDecodeError = static_cast<int32_t>(0xe007c013);

// Protection class WhenPasscodeSetThisDeviceOnly (key_class_akpu): unavailable without a passcode.
constexpr uint32_t kKeyClassAkpu = 12;

// Only symmetric ref-keys (key_type_sym = 0) are modeled; asymmetric/EC/attestation key types
// require SEP hardware and public-key generation, so they return kReturnUnsupported.
constexpr int64_t kKeyTypeSym = 0;

// Internal envelope markers for software ref-keys and their ciphertexts (there is no SEP).
constexpr uint32_t kRefKeyMagic = 0x4b524449u;     // 'IDRK'
constexpr uint32_t kRefCipherMagic = 0x43524449u;  // 'IDRC'
constexpr size_t kRefKeyIdSize = 16;
constexpr size_t kRefKeyIdFieldSize = 4 + kRefKeyIdSize;
constexpr size_t kCipherHeaderSize = 4 + 4 + kRefKeyIdSize;

// ---- minimal canonical ASN.1 DER reader & writer -------------------------------------------

struct DerView {
  const uint8_t* data = nullptr;
  size_t len = 0;
};

constexpr uint8_t kTagBool = 0x01;
constexpr uint8_t kTagInt = 0x02;
constexpr uint8_t kTagOctet = 0x04;
constexpr uint8_t kTagUtf8 = 0x0c;
constexpr uint8_t kTagSeq = 0x30;
constexpr uint8_t kTagSet = 0x31;

inline bool read_tlv(DerView in, uint8_t& tag, DerView& val, size_t& elem_len) {
  if (!in.data || in.len < 2) return false;
  tag = in.data[0];
  size_t off = 2;
  size_t body = in.data[1];
  if (body & 0x80) {
    const size_t n = body & 0x7f;
    if (n == 0 || n > 4 || in.len < 2 + n) return false;
    if (in.data[2] == 0) return false;  // reject non-minimal length
    body = 0;
    for (size_t i = 0; i < n; ++i) body = (body << 8) | in.data[2 + i];
    if (body < 0x80) return false;  // must use short form
    off = 2 + n;
  }
  if (body > in.len - off) return false;
  val = {in.data + off, body};
  elem_len = off + body;
  return true;
}

inline bool read_exact_tlv(DerView in, uint8_t expected_tag, DerView& val) {
  uint8_t tag = 0;
  size_t elem_len = 0;
  return read_tlv(in, tag, val, elem_len) && tag == expected_tag && elem_len == in.len;
}

inline bool read_bool(DerView in, bool& out) {
  DerView val;
  if (!read_exact_tlv(in, kTagBool, val) || val.len != 1) return false;
  if (val.data[0] == 0x00) { out = false; return true; }
  // Security's der_encode_boolean writes 0x01 for true; canonical DER writes 0xff.
  if (val.data[0] == 0xff || val.data[0] == 0x01) { out = true; return true; }
  return false;
}

inline bool read_int(DerView in, int64_t& out) {
  DerView val;
  if (!read_exact_tlv(in, kTagInt, val) || val.len == 0 || val.len > 8) return false;
  if (val.len > 1) {
    const bool redundant_zero = val.data[0] == 0x00 && (val.data[1] & 0x80) == 0;
    const bool redundant_ones = val.data[0] == 0xff && (val.data[1] & 0x80) != 0;
    if (redundant_zero || redundant_ones) return false;
  }
  uint64_t acc = (val.data[0] & 0x80) ? ~uint64_t{0} : 0;
  for (size_t i = 0; i < val.len; ++i) acc = (acc << 8) | val.data[i];
  out = static_cast<int64_t>(acc);
  return true;
}

inline bool str_eq(DerView s, const char* lit) {
  const size_t n = strlen(lit);
  return s.len == n && (n == 0 || memcmp(s.data, lit, n) == 0);
}

inline bool view_eq(DerView a, DerView b) {
  return a.len == b.len && (a.len == 0 || memcmp(a.data, b.data, a.len) == 0);
}

constexpr size_t kMaxDictEntries = 64;

// Walks a DER dictionary (SET of (UTF8String, value) SEQUENCE pairs). Validates framing of
// every entry and rejects duplicate keys or oversized dictionaries; returns false if malformed
// or if `fn` returns false.
template <typename Fn>
inline bool dict_walk(DerView dict, Fn&& fn) {
  DerView body;
  if (!read_exact_tlv(dict, kTagSet, body)) return false;
  DerView seen_keys[kMaxDictEntries];
  size_t seen_count = 0;
  size_t at = 0;
  while (at < body.len) {
    uint8_t entry_tag = 0;
    DerView entry_body;
    size_t entry_len = 0;
    if (!read_tlv({body.data + at, body.len - at}, entry_tag, entry_body, entry_len) ||
        entry_tag != kTagSeq)
      return false;
    uint8_t key_tag = 0, val_tag = 0;
    DerView key_str, val_body;
    size_t key_len = 0, val_len = 0;
    if (!read_tlv(entry_body, key_tag, key_str, key_len) || key_tag != kTagUtf8) return false;
    if (seen_count >= kMaxDictEntries) return false;
    for (size_t i = 0; i < seen_count; ++i)
      if (view_eq(seen_keys[i], key_str)) return false;
    seen_keys[seen_count++] = key_str;
    DerView val_slice{entry_body.data + key_len, entry_body.len - key_len};
    if (!read_tlv(val_slice, val_tag, val_body, val_len) || key_len + val_len != entry_body.len)
      return false;
    if (!fn(key_str, DerView{val_slice.data, val_len})) return false;
    at += entry_len;
  }
  return true;
}

inline bool dict_validate(DerView dict) {
  return dict_walk(dict, [](DerView, DerView) { return true; });
}

inline bool dict_find(DerView dict, const char* key, DerView& out_val) {
  bool found = false;
  out_val = {};
  const bool valid = dict_walk(dict, [&](DerView k, DerView v) {
    if (!found && str_eq(k, key)) {
      found = true;
      out_val = v;
    }
    return true;
  });
  return valid && found;
}

inline void write_tlv(std::vector<uint8_t>& out, uint8_t tag, const uint8_t* data, size_t len) {
  out.push_back(tag);
  if (len < 0x80) {
    out.push_back(static_cast<uint8_t>(len));
  } else {
    uint8_t buf[sizeof(size_t)];
    size_t n = 0;
    for (size_t tmp = len; tmp; tmp >>= 8) buf[n++] = static_cast<uint8_t>(tmp & 0xff);
    out.push_back(static_cast<uint8_t>(0x80 | n));
    while (n--) out.push_back(buf[n]);
  }
  if (len) out.insert(out.end(), data, data + len);
}

inline void write_int(std::vector<uint8_t>& out, int64_t v) {
  uint8_t buf[8];
  for (int i = 7; i >= 0; --i) {
    buf[i] = static_cast<uint8_t>(v & 0xff);
    v >>= 8;
  }
  size_t start = 0;
  while (start < 7) {
    const bool drop_zero = buf[start] == 0x00 && (buf[start + 1] & 0x80) == 0;
    const bool drop_ones = buf[start] == 0xff && (buf[start + 1] & 0x80) != 0;
    if (!drop_zero && !drop_ones) break;
    ++start;
  }
  write_tlv(out, kTagInt, buf + start, 8 - start);
}

inline void write_utf8(std::vector<uint8_t>& out, const char* s) {
  write_tlv(out, kTagUtf8, reinterpret_cast<const uint8_t*>(s), strlen(s));
}

inline void write_octet(std::vector<uint8_t>& out, const uint8_t* data, size_t len) {
  write_tlv(out, kTagOctet, data, len);
}

inline std::vector<uint8_t> make_dict_entry(const char* key, const uint8_t* val_der, size_t val_len) {
  std::vector<uint8_t> pair;
  write_utf8(pair, key);
  pair.insert(pair.end(), val_der, val_der + val_len);
  std::vector<uint8_t> seq;
  write_tlv(seq, kTagSeq, pair.data(), pair.size());
  return seq;
}

inline void write_dict(std::vector<uint8_t>& out, std::vector<std::vector<uint8_t>> entries) {
  // Canonical DER SET ordering: sort encoded SEQUENCE elements lexicographically.
  std::sort(entries.begin(), entries.end());
  std::vector<uint8_t> body;
  for (const auto& e : entries) body.insert(body.end(), e.begin(), e.end());
  write_tlv(out, kTagSet, body.data(), body.size());
}

// ---- ACL policy enforcement (no passcode, no biometry) -------------------------------------

inline bool is_supported_acl_op(DerView k) {
  return str_eq(k, "dacl") || str_eq(k, "oe") || str_eq(k, "od") || str_eq(k, "odel");
}

// Validates a keybag protection class before use. Rejects values outside 32-bit unsigned range
// and refuses key_class_akpu (WhenPasscodeSetThisDeviceOnly, with or without generation bits)
// on a device without a passcode.
inline int32_t check_key_class(int64_t key_class, int32_t range_err) {
  if (key_class < 0 || key_class > 0xffffffffll) return range_err;
  if ((static_cast<uint32_t>(key_class) & 0x1fu) == kKeyClassAkpu) return kReturnNotFound;
  return kReturnSuccess;
}

// Extracts external data from a DER dict, rejecting conflicting "ed" and "ad" aliases.
inline bool find_external_data(DerView dict, DerView& out_ed) {
  DerView ed{}, ad{};
  const bool has_ed = dict_find(dict, "ed", ed);
  const bool has_ad = dict_find(dict, "ad", ad);
  if (has_ed && has_ad) return false;
  out_ed = has_ed ? ed : ad;
  return true;
}

// Checks whether `ed` (the external_data DER dictionary attached to a ref-key) permits `op`.
// Absent or empty `acl` is unconstrained (matching SecAccessControl's empty-ACL default).
// A non-empty `acl` must grant at least one supported operation ("dacl", "oe", "od", "odel")
// with BOOLEAN true; metadata alone (e.g. only "prp": false), unsupported operation keys, or
// non-true constraints are refused with kReturnPolicyError.
inline int32_t check_acl(DerView ed, const char* op) {
  if (!ed.data) return kReturnSuccess;
  // aks_params_set_data wraps external_data as an OCTET STRING containing the DER plist dict.
  DerView dict = ed;
  if (ed.len >= 2 && ed.data[0] == kTagOctet) {
    if (!read_exact_tlv(ed, kTagOctet, dict)) return kReturnPolicyInvalid;
    if (dict.len == 0) return kReturnSuccess;
  }
  if (!dict_validate(dict)) return kReturnPolicyInvalid;

  DerView acl;
  if (!dict_find(dict, "acl", acl)) return kReturnSuccess;
  if (!dict_validate(acl)) return kReturnPolicyInvalid;

  bool has_prp = false;
  bool has_prp_true = false;
  bool bad_prp = false;
  bool has_unsupported_or_false = false;
  size_t op_entries = 0;
  DerView op_constraint{};
  DerView dacl_constraint{};

  dict_walk(acl, [&](DerView k, DerView v) {
    if (str_eq(k, "prp")) {
      has_prp = true;
      bool req = false;
      if (!read_bool(v, req)) bad_prp = true;
      else if (req) has_prp_true = true;
      return true;
    }
    ++op_entries;
    if (!is_supported_acl_op(k)) {
      has_unsupported_or_false = true;
      return true;
    }
    bool b = false;
    if (!read_bool(v, b) || !b) has_unsupported_or_false = true;
    if (op && str_eq(k, op)) op_constraint = v;
    if (str_eq(k, "dacl")) dacl_constraint = v;
    return true;
  });

  if (bad_prp) return kReturnPolicyInvalid;
  if (has_prp_true || has_unsupported_or_false) return kReturnPolicyError;
  // Empty acl ({}) is unconstrained; a non-empty acl with only metadata (e.g. prp: false)
  // and no operation grants permits nothing.
  if (op_entries == 0) return has_prp ? kReturnPolicyError : kReturnSuccess;
  if (!op) return kReturnSuccess;

  DerView chosen = op_constraint.data ? op_constraint : dacl_constraint;
  bool allowed = false;
  if (!chosen.data || !read_bool(chosen, allowed) || !allowed) return kReturnPolicyError;
  return kReturnSuccess;
}

// ---- ref-key blob and cipher envelope helpers ----------------------------------------------

struct ParsedRefKey {
  int64_t key_class = 0;
  int64_t key_type = 0;
  uint8_t key_id[kRefKeyIdSize]{};
  DerView ed{};
};

inline int32_t parse_ref_key_blob(DerView blob, ParsedRefKey& parsed) {
  if (!dict_validate(blob)) return kReturnDecodeError;
  DerView inner_rk;
  if (!dict_find(blob, "rk", inner_rk) || !dict_validate(inner_rk)) return kReturnDecodeError;

  DerView bc_der, kt_der, kv_der, id_der, id_bytes;
  int64_t kv = 0;
  if (!dict_find(inner_rk, "bc", bc_der) || !read_int(bc_der, parsed.key_class))
    return kReturnDecodeError;
  if (!dict_find(inner_rk, "kt", kt_der) || !read_int(kt_der, parsed.key_type))
    return kReturnDecodeError;
  if (!dict_find(inner_rk, "kv", kv_der) || !read_int(kv_der, kv) || kv != 1)
    return kReturnDecodeError;
  if (!dict_find(inner_rk, "id", id_der) || !read_exact_tlv(id_der, kTagOctet, id_bytes) ||
      id_bytes.len != kRefKeyIdFieldSize)
    return kReturnDecodeError;

  uint32_t magic = 0;
  memcpy(&magic, id_bytes.data, 4);
  if (magic != kRefKeyMagic) return kReturnDecodeError;
  memcpy(parsed.key_id, id_bytes.data + 4, kRefKeyIdSize);

  DerView ed;
  if (!find_external_data(blob, ed)) return kReturnDecodeError;
  parsed.ed = ed;
  if (parsed.key_type != kKeyTypeSym) return kReturnUnsupported;
  return check_key_class(parsed.key_class, kReturnDecodeError);
}

using RandomFn = bool (*)(uint8_t* dst, size_t len);

inline bool default_random(uint8_t* dst, size_t len) {
  size_t done = 0;
  while (done < len) {
    const ssize_t n = getrandom(dst + done, len - done, 0);
    if (n < 0) {
      if (errno == EINTR) continue;
      return false;
    }
    if (n == 0) return false;
    done += static_cast<size_t>(n);
  }
  return true;
}

inline int32_t build_ref_key_blob(int64_t key_class, int64_t key_type, DerView ed,
                                  uint8_t key_id_out[kRefKeyIdSize], std::vector<uint8_t>& blob_out,
                                  RandomFn rng) {
  if (key_type != kKeyTypeSym) return kReturnUnsupported;
  if (int32_t r = check_key_class(key_class, kReturnBadArgument)) return r;
  if (int32_t r = check_acl(ed, nullptr)) return r;
  if (!rng(key_id_out, kRefKeyIdSize)) return kReturnError;

  uint8_t id_buf[kRefKeyIdFieldSize];
  memcpy(id_buf, &kRefKeyMagic, 4);
  memcpy(id_buf + 4, key_id_out, kRefKeyIdSize);

  std::vector<uint8_t> bc_der, kt_der, kv_der, id_der;
  write_int(bc_der, key_class);
  write_int(kt_der, key_type);
  write_int(kv_der, 1);  // version 1: aks_ref_key_decrypt sends ciphertext directly under "d"
  write_octet(id_der, id_buf, sizeof id_buf);

  std::vector<uint8_t> inner_rk;
  write_dict(inner_rk, {
                           make_dict_entry("bc", bc_der.data(), bc_der.size()),
                           make_dict_entry("kt", kt_der.data(), kt_der.size()),
                           make_dict_entry("kv", kv_der.data(), kv_der.size()),
                           make_dict_entry("id", id_der.data(), id_der.size()),
                       });

  std::vector<std::vector<uint8_t>> outer_entries;
  outer_entries.push_back(make_dict_entry("rk", inner_rk.data(), inner_rk.size()));
  if (ed.data) outer_entries.push_back(make_dict_entry("ed", ed.data, ed.len));

  blob_out.clear();
  write_dict(blob_out, std::move(outer_entries));
  return kReturnSuccess;
}

// Like selector 10 (aks_wrap_key) in kernel/iokit.cpp, there is no SEP here and nothing
// that keeps secrets from whoever holds the files: this software envelope stores plaintext
// tagged with magic, class, and key id (no cryptographic confidentiality or integrity), and
// only unseals with the matching ref-key and protection class.
inline void seal_payload(int64_t key_class, const uint8_t key_id[kRefKeyIdSize], DerView plain,
                         std::vector<uint8_t>& cipher_der) {
  std::vector<uint8_t> env(kCipherHeaderSize + plain.len);
  const uint32_t cls32 = static_cast<uint32_t>(key_class);
  memcpy(env.data(), &kRefCipherMagic, 4);
  memcpy(env.data() + 4, &cls32, 4);
  memcpy(env.data() + 8, key_id, kRefKeyIdSize);
  if (plain.len) memcpy(env.data() + kCipherHeaderSize, plain.data, plain.len);
  cipher_der.clear();
  write_octet(cipher_der, env.data(), env.size());
}

inline int32_t unseal_payload(const ParsedRefKey& rk, DerView cipher_der,
                              std::vector<uint8_t>& plain_der) {
  DerView env;
  if (!read_exact_tlv(cipher_der, kTagOctet, env) || env.len < kCipherHeaderSize)
    return kReturnDecodeError;

  uint32_t magic = 0, cls32 = 0;
  memcpy(&magic, env.data, 4);
  memcpy(&cls32, env.data + 4, 4);
  if (magic != kRefCipherMagic || cls32 != static_cast<uint32_t>(rk.key_class) ||
      memcmp(env.data + 8, rk.key_id, kRefKeyIdSize) != 0)
    return kReturnDecodeError;

  plain_der.clear();
  write_octet(plain_der, env.data + kCipherHeaderSize, env.len - kCipherHeaderSize);
  return kReturnSuccess;
}

// Handles AppleKeyStore selector 43 (0x2b): input is a DER dictionary carrying operation "o"
// and operation parameters; output is written to `out`.
inline int32_t ref_key_method(int32_t /*keybag_handle*/, const uint8_t* in, size_t in_len,
                              std::vector<uint8_t>& out, RandomFn rng = default_random) {
  out.clear();
  const DerView req{in, in_len};
  if (!dict_validate(req)) return kReturnBadArgument;

  DerView op_der, op_str;
  if (!dict_find(req, "o", op_der) || !read_exact_tlv(op_der, kTagUtf8, op_str))
    return kReturnBadArgument;

  if (str_eq(op_str, "oc")) {
    DerView bc_der, kt_der, ed_der;
    int64_t key_class = 0, key_type = 0;
    if (!dict_find(req, "bc", bc_der) || !read_int(bc_der, key_class)) return kReturnBadArgument;
    if (!dict_find(req, "kt", kt_der) || !read_int(kt_der, key_type)) return kReturnBadArgument;
    if (!find_external_data(req, ed_der)) return kReturnBadArgument;
    uint8_t key_id[kRefKeyIdSize];
    return build_ref_key_blob(key_class, key_type, ed_der, key_id, out, rng);
  }

  // SecAccessControl names encrypt/wrap with kAKSKeyOpEncrypt ("oe") and decrypt/unwrap with
  // kAKSKeyOpDecrypt ("od"), so wrap/unwrap check the corresponding "oe"/"od" ACL entry.
  if (str_eq(op_str, "oe") || str_eq(op_str, "ow")) {
    DerView rk_der, data_der, plain;
    if (!dict_find(req, "rk", rk_der) || !dict_find(req, "d", data_der) ||
        !read_exact_tlv(data_der, kTagOctet, plain))
      return kReturnBadArgument;
    ParsedRefKey rk;
    if (int32_t r = parse_ref_key_blob(rk_der, rk)) return r;
    if (int32_t r = check_acl(rk.ed, "oe")) return r;
    seal_payload(rk.key_class, rk.key_id, plain, out);
    return kReturnSuccess;
  }

  if (str_eq(op_str, "od") || str_eq(op_str, "ouw")) {
    DerView rk_der, data_der;
    if (!dict_find(req, "rk", rk_der) || !dict_find(req, "d", data_der)) return kReturnBadArgument;
    ParsedRefKey rk;
    if (int32_t r = parse_ref_key_blob(rk_der, rk)) return r;
    if (int32_t r = check_acl(rk.ed, "od")) return r;
    return unseal_payload(rk, data_der, out);
  }

  if (str_eq(op_str, "ocwe") || str_eq(op_str, "ocww")) {
    DerView bc_der, kt_der, data_der, plain, ed_der;
    int64_t key_class = 0, key_type = 0;
    if (!dict_find(req, "bc", bc_der) || !read_int(bc_der, key_class)) return kReturnBadArgument;
    if (!dict_find(req, "kt", kt_der) || !read_int(kt_der, key_type)) return kReturnBadArgument;
    if (!dict_find(req, "d", data_der) || !read_exact_tlv(data_der, kTagOctet, plain))
      return kReturnBadArgument;
    if (!find_external_data(req, ed_der)) return kReturnBadArgument;
    // Reject unsupported key types before ACL/RNG checks so kReturnUnsupported wins consistently.
    if (key_type != kKeyTypeSym) return kReturnUnsupported;
    if (int32_t r = check_acl(ed_der, "oe")) return r;

    uint8_t key_id[kRefKeyIdSize];
    std::vector<uint8_t> blob_der, cipher_der;
    if (int32_t r = build_ref_key_blob(key_class, key_type, ed_der, key_id, blob_der, rng)) return r;
    seal_payload(key_class, key_id, plain, cipher_der);

    // aks_ref_key_create_and_{encrypt,wrap} expects a SEQUENCE of two OCTET STRINGs:
    // [0] ciphertext DER, [1] ref-key blob DER.
    std::vector<uint8_t> body;
    write_octet(body, cipher_der.data(), cipher_der.size());
    write_octet(body, blob_der.data(), blob_der.size());
    write_tlv(out, kTagSeq, body.data(), body.size());
    return kReturnSuccess;
  }

  // Stateless software model: validates the blob, protection class, and delete ACL, but keeps
  // no server-side revocation table (callers already drop the ref-key blob on delete).
  if (str_eq(op_str, "odel")) {
    DerView rk_der;
    if (!dict_find(req, "rk", rk_der)) return kReturnBadArgument;
    ParsedRefKey rk;
    if (int32_t r = parse_ref_key_blob(rk_der, rk)) return r;
    if (int32_t r = check_acl(rk.ed, "odel")) return r;
    return kReturnSuccess;
  }

  return kReturnUnsupported;
}

}  // namespace idroid::aks
