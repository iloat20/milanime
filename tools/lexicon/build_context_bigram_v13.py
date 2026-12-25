#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""v0.9.194：低阈值词级 bigram 上下文表（train 文章级划分）。
相比 v0.9.192：把同音桶内上下文证据门槛从 count>=2/2x、词权重>=800 放宽到
count>=1/2x、词权重>=200，每桶上限 16→64，以覆盖“需要→承受/一个→亮点”等
中小样本搭配；仍要求目标词严格支配桶内其他词，避免无竞争噪声。
"""
from __future__ import annotations
import argparse, collections, json, re, sqlite3
import jieba
HAN = re.compile(r"^[\u4e00-\u9fff]+$")
SPLIT_RE = re.compile(r"[。！？；\n]+")
BLOCKED = ("政治","政府","军事","战争","历史","王朝","皇帝","宗教","民族","独立","主义","极权","宪兵","战役","殖民","侵略")
MIN_BUCKET_TOP_WEIGHT = 200
MIN_COMMON_WEIGHT = 200
MAX_BUCKET_WORDS = 8
MIN_CTX_COUNT = 1
MAX_CTX_PER_BUCKET = 64
MIN_PREV_LEN = 2
MAX_PREV_LEN = 4
def blocked(t): return any(w in t for w in BLOCKED)
def load_buckets(db):
    con=sqlite3.connect(db); keys=collections.defaultdict(dict)
    for (t,) in con.execute("select name from sqlite_master where type='table' and name like 'tbl_%'"):
        for k,v,w in con.execute(f'select key,value,weight from "{t}"'):
            k=str(k or ""); v=str(v or ""); w=int(w or 0)
            if HAN.match(v) and 2<=len(v)<=4: keys[k][v]=max(keys[k].get(v,0),w)
    con.close()
    buckets={k:b for k,b in keys.items() if 2<=len(b)<=MAX_BUCKET_WORDS and max(b.values())>=MIN_BUCKET_TOP_WEIGHT}
    w2b={}
    for k,b in buckets.items():
        for v in b:
            if v not in w2b or max(b.values())>max(buckets[w2b[v]].values()): w2b[v]=k
    return buckets,w2b
def main():
    ap=argparse.ArgumentParser()
    ap.add_argument('--corpus-jsonl',required=True); ap.add_argument('--db',required=True)
    ap.add_argument('--out',required=True); ap.add_argument('--audit',required=True)
    args=ap.parse_args()
    buckets,w2b=load_buckets(args.db)
    all_after=collections.defaultdict(collections.Counter)
    word_hits=0; han_seen=0; articles=0
    for line in open(args.corpus_jsonl,encoding='utf-8'):
        if not line.strip(): continue
        a=json.loads(line); articles+=1
        if blocked(a.get('title','')) or blocked(a.get('text','')[:500]): continue
        for sent in SPLIT_RE.split(a.get('text','')):
            if len(sent)<16 or blocked(sent): continue
            prev=''
            for tok in jieba.cut(sent,cut_all=False,HMM=False):
                if not tok or not HAN.match(tok): prev=''; continue
                han_seen+=len(tok)
                if prev and MIN_PREV_LEN<=len(prev)<=MAX_PREV_LEN and tok in w2b:
                    all_after[prev][tok]+=1
                    word_hits+=1
                prev=tok
    selected=[]
    for prev,counts in all_after.items():
        if blocked(prev): continue
        by_bucket=collections.defaultdict(dict)
        for word,cnt in counts.items():
            key=w2b.get(word)
            if key is None: continue
            b=buckets[key]
            if b.get(word,0)>=MIN_COMMON_WEIGHT and max(b.values())>=MIN_COMMON_WEIGHT:
                by_bucket[key][word]=cnt
        for key,wc in by_bucket.items():
            best_word,best=max(wc.items(), key=lambda kv:(kv[1],kv[0]))
            other=max((v for w,v in wc.items() if w!=best_word), default=0)
            if best<MIN_CTX_COUNT or best<other*2: continue
            score=min(1_000_000,650_000 + min(best,60)*3000 + (best-other)*1500)
            selected.append((prev,best_word,key.replace("'"," "),score,best,other,key))
    selected.sort(key=lambda r:(-r[3],r[0]))
    cnt=collections.Counter(); final=[]
    for r in selected:
        if cnt[r[6]]>=MAX_CTX_PER_BUCKET: continue
        cnt[r[6]]+=1; final.append(r)
    with open(args.out,'w',encoding='utf-8') as f:
        f.write('# v0.9.194 低阈值前一词 bigram 上下文同音词表（train 文章级划分，工具生成勿手改）\n')
        f.write('# 列：前一词/前文后缀<TAB>下一词<TAB>全拼(空格分隔)<TAB>NWX1分值<TAB>计数:桶内其他词最大计数\n')
        for prev,word,py,score,best,other,key in final:
            f.write(f'{prev}\t{word}\t{py}\t{score}\t{best}:{other}\n')
    sample=sorted(final,key=lambda r:(-r[4],r[0]))[:60]
    with open(args.audit,'w',encoding='utf-8') as f:
        f.write('# v0.9.194 低阈值词级 bigram 上下文统计审计\n\n')
        f.write(f'- 语料：`corpus/train_articles.jsonl`（文章级 train）；文章 {articles}，汉字约 {han_seen/1e6:.1f}M。\n')
        f.write(f'- 目标命中 {word_hits}；入选 {len(final)} 条，覆盖 {len(cnt)} 个同音桶。\n')
        f.write(f'- 规则：前一词 {MIN_PREV_LEN}–{MAX_PREV_LEN} 汉字；目标词与桶内最高权重均 ≥{MIN_COMMON_WEIGHT}；计数 ≥{MIN_CTX_COUNT} 且 ≥2×桶内其他词；每桶最多 {MAX_CTX_PER_BUCKET} 条。\n\n## 抽样\n\n| 前一词 | 下一词 | 计数 | 其他最大 |\n|---|---|---:|---:|\n')
        for prev,word,py,score,best,other,key in sample:
            f.write(f'| {prev} | {word} | {best} | {other} |\n')
    print(f'写出 {len(final)} 条 -> {args.out}，覆盖 {len(cnt)} 桶',flush=True)
if __name__=='__main__': main()
