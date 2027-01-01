#!/usr/bin/env python3
"""按构建类型生成清单：release(dbg=0) 剔除仅调试用的 AgentChannelReceiver。"""
import re
import sys

src, dst, release = sys.argv[1], sys.argv[2], sys.argv[3]
s = open(src, encoding="utf-8").read()
if release == "1":
    s2 = re.sub(
        r'\s*<receiver[^>]*android:name="com\.sanbuff\.vdesk\.(?:agent\.)?AgentChannelReceiver"[^>]*>[\s\S]*?</receiver>',
        "", s)
    if s2 == s:
        raise SystemExit("AgentChannelReceiver receiver block not found in manifest")
    s = s2
    # 正式包非调试：确保 android:debuggable="false"（源清单现在默认就是 false；兼容仍为 true 的旧写法）
    s3 = s.replace('android:debuggable="true"', 'android:debuggable="false"')
    if s3 == s and 'android:debuggable="false"' not in s:
        raise SystemExit('android:debuggable not found in manifest')
    s = s3
open(dst, "w", encoding="utf-8").write(s)
