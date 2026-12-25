"""把原生命令封装成 local genrule。

Bazel 只负责：源码变更纳入输入、提供可缓存 target、串起依赖图。
依赖解析、编译、测试仍由各语言自己的包管理器和工具链完成。
"""

def native_stamp(name, srcs, cmd, visibility = ["//visibility:public"]):
    native.genrule(
        name = name,
        srcs = srcs,
        outs = [name + ".stamp"],
        cmd = """
set -eu
OUT="$$(pwd)/$@"
%s
printf 'ok\n' > "$$OUT"
""" % cmd,
        local = True,
        visibility = visibility,
    )
