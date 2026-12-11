import signal, sys, time

gc, L, C, mode = sys.argv[1:5]
n = 0


def on_quit(sig, frm):
    global n
    n += 1
    if mode == "ignore":
        return
    ms = 60 if (mode == "slow3" and n == 3) else 3.5
    with open(L, "a") as f:
        f.write('2026-10-24 18:30:00\nFull thread dump OpenJDK\n"main" #1\n   java.lang.Thread.State: RUNNABLE\n\tat zombie.Foo.bar(Foo.java:1)\n\n')
    with open(gc, "a") as f:
        f.write('[2026-10-24T18:30:00.000+0800][1.0s][safepoint] Safepoint "PrintThreads", Time since last: 1 ns, '
                'Reaching safepoint: 1 ns, At safepoint: 1 ns, Leaving safepoint: 1 ns, Total: %d ns\n' % int(ms * 1e6))
    if mode == "wd2" and n == 2:
        with open(C, "a") as f:
            f.write("LOG  : General      f:5 st:1,000> [MinidoracatJavaPatch][MainLoopWatchdog] 主迴圈已凍結 5675ms\n")


signal.signal(signal.SIGQUIT, on_quit)
frame = 0
while True:
    frame += 10
    with open(C, "a") as fh:
        fh.write("LOG  : General      f:%d st:%s> tick\n" % (frame, format(int(time.time() * 1000), ",")))
    time.sleep(1)
