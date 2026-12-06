"""KV-cached sampling for Kronos. Same maths as model.kronos.auto_regressive_inference (no context
sliding needed while L + pred_len <= max_context), but the shared context is run once per window
instead of once per sample per step, and every sampled path is returned instead of their mean."""
import math
import torch
import torch.nn.functional as F


def _rope(x, pos, inv_freq):
    # x: (..., T, hd); pos: (T,)
    freqs = torch.outer(pos.to(inv_freq.dtype), inv_freq)
    emb = torch.cat((freqs, freqs), -1)
    cos, sin = emb.cos(), emb.sin()
    x1, x2 = x.chunk(2, -1)
    return x * cos + torch.cat((-x2, x1), -1) * sin


def _heads(t, h):
    # (..., T, d) -> (..., h, T, hd)
    *lead, T, d = t.shape
    return t.view(*lead, T, h, d // h).transpose(-3, -2)


def block_prefix(block, x):
    """Run a TransformerBlock over a shared prefix x (B, L, d). Returns output and (K, V) (B,h,L,hd)."""
    a = block.self_attn
    h = a.n_heads
    xn = block.norm1(x)
    q, k, v = _heads(a.q_proj(xn), h), _heads(a.k_proj(xn), h), _heads(a.v_proj(xn), h)
    pos = torch.arange(x.shape[1])
    q, k = _rope(q, pos, a.rotary.inv_freq), _rope(k, pos, a.rotary.inv_freq)
    o = F.scaled_dot_product_attention(q, k, v, is_causal=True)
    o = o.transpose(1, 2).reshape(x.shape)
    x = x + a.out_proj(o)
    x = x + block.ffn(block.norm2(x))
    return x, (k, v)


def _attend(q, Kp, Vp, Ks, Vs, causal_suffix):
    """q: (B,S,h,T,hd); prefix Kp,Vp: (B,h,Lp,hd) shared by S samples; suffix Ks,Vs: (B,S,h,Ts,hd) or None."""
    B, S, h, T, hd = q.shape
    scale = 1.0 / math.sqrt(hd)
    qp = q.permute(0, 2, 1, 3, 4).reshape(B, h, S * T, hd)
    sp = (qp @ Kp.transpose(-1, -2)) * scale                       # (B,h,S*T,Lp)
    sp = sp.view(B, h, S, T, -1).permute(0, 2, 1, 3, 4)            # (B,S,h,T,Lp)
    if Ks is not None:
        ss = (q @ Ks.transpose(-1, -2)) * scale                    # (B,S,h,T,Ts)
        if causal_suffix:
            Ts = Ks.shape[-2]
            m = torch.ones(T, Ts, dtype=torch.bool).tril(Ts - T)
            ss = ss.masked_fill(~m, float("-inf"))
        w = torch.softmax(torch.cat([sp, ss], -1), -1)
        Lp = Kp.shape[-2]
        out = (w[..., :Lp].permute(0, 2, 1, 3, 4).reshape(B, h, S * T, Lp) @ Vp)
        out = out.view(B, h, S, T, hd).permute(0, 2, 1, 3, 4) + w[..., Lp:] @ Vs
    else:
        w = torch.softmax(sp, -1)
        out = (w.permute(0, 2, 1, 3, 4).reshape(B, h, S * T, -1) @ Vp).view(B, h, S, T, hd).permute(0, 2, 1, 3, 4)
    return out                                                      # (B,S,h,T,hd)


def block_suffix(block, x, pos0, Kp, Vp, Ks=None, Vs=None):
    """x: (B,S,T,d) new tokens at positions pos0.. ; attends to prefix + earlier suffix + itself (causal)."""
    a = block.self_attn
    h = a.n_heads
    B, S, T, d = x.shape
    xn = block.norm1(x)
    q, k, v = _heads(a.q_proj(xn), h), _heads(a.k_proj(xn), h), _heads(a.v_proj(xn), h)
    pos = torch.arange(pos0, pos0 + T)
    q, k = _rope(q, pos, a.rotary.inv_freq), _rope(k, pos, a.rotary.inv_freq)
    Ks = k if Ks is None else torch.cat([Ks, k], -2)
    Vs = v if Vs is None else torch.cat([Vs, v], -2)
    o = _attend(q, Kp, Vp, Ks, Vs, causal_suffix=True)
    o = o.transpose(-3, -2).reshape(B, S, T, d)
    x = x + a.out_proj(o)
    x = x + block.ffn(block.norm2(x))
    return x, Ks, Vs


@torch.no_grad()
def sample_paths(tok, mdl, x, xs, ys, pred_len, samples, T=1.0, top_p=0.9, clip=5.0):
    """x: (B,L,6) normalised float32; xs: (B,L,5); ys: (B,pred_len,5) numpy. Returns (B,S,pred_len,6) numpy."""
    from model.kronos import sample_from_logits
    x = torch.clip(torch.as_tensor(x), -clip, clip)
    xs, ys = torch.as_tensor(xs), torch.as_tensor(ys)
    B, L, _ = x.shape
    S = samples
    pre, post = tok.encode(x, half=True)                            # (B,L) each

    # --- Kronos prefix ---
    h = mdl.embedding([pre, post]) + mdl.time_emb(xs)
    caches = []
    for blk in mdl.transformer:
        h, kv = block_prefix(blk, h)
        caches.append(kv)
    H = mdl.norm(h)                                                 # (B,L,d)
    ca = mdl.dep_layer.cross_attn
    nh = ca.n_heads
    K2p, V2p = _heads(ca.k_proj(H), nh), _heads(ca.v_proj(H), nh)   # no RoPE: q_len==1 at inference
    K2s = V2s = None
    suf = [(None, None)] * len(caches)
    h_last = H[:, -1:, :].unsqueeze(1).expand(B, S, 1, H.shape[-1])  # (B,S,1,d)
    gen1, gen2 = [], []
    for i in range(pred_len):
        logits1 = mdl.head(h_last).reshape(B * S, -1)
        s1 = sample_from_logits(logits1, temperature=T, top_k=0, top_p=top_p, sample_logits=True).view(B, S, 1)
        sib = mdl.embedding.emb_s1(s1)                              # (B,S,1,d)
        q2 = _heads(ca.q_proj(sib), nh)                             # (B,S,h,1,hd)
        o2 = _attend(q2, K2p, V2p, K2s, V2s, causal_suffix=False)
        o2 = ca.out_proj(o2.transpose(-3, -2).reshape(B, S, 1, -1))
        x2 = mdl.dep_layer.norm(h_last + o2)
        logits2 = mdl.head.cond_forward(x2).reshape(B * S, -1)
        s2 = sample_from_logits(logits2, temperature=T, top_k=0, top_p=top_p, sample_logits=True).view(B, S, 1)
        gen1.append(s1); gen2.append(s2)
        if i == pred_len - 1:
            break
        e = mdl.embedding([s1, s2]) + mdl.time_emb(ys[:, i:i + 1].unsqueeze(1).expand(B, S, 1, 5).reshape(B * S, 1, 5)).view(B, S, 1, -1)
        new = []
        for blk, (Kp, Vp), (Ks, Vs) in zip(mdl.transformer, caches, suf):
            e, Ks, Vs = block_suffix(blk, e, L + i, Kp, Vp, Ks, Vs)
            new.append((Ks, Vs))
        suf = new
        h_last = mdl.norm(e)
        k2, v2 = _heads(ca.k_proj(h_last), nh), _heads(ca.v_proj(h_last), nh)
        K2s = k2 if K2s is None else torch.cat([K2s, k2], -2)
        V2s = v2 if V2s is None else torch.cat([V2s, v2], -2)

    g1, g2 = torch.cat(gen1, -1), torch.cat(gen2, -1)              # (B,S,P)
    # --- tokenizer decode: prefix once, generated suffix per sample ---
    z = tok.post_quant_embed(tok.indices_to_bits([pre, post], half=True))
    dcache = []
    for blk in tok.decoder:
        z, kv = block_prefix(blk, z)
        dcache.append(kv)
    zs = tok.post_quant_embed(tok.indices_to_bits([g1, g2], half=True))  # (B,S,P,d)
    for blk, (Kp, Vp) in zip(tok.decoder, dcache):
        zs, _, _ = block_suffix(blk, zs, L, Kp, Vp)
    return tok.head(zs).numpy()                                     # (B,S,P,6)
