"""Entry point. No arguments: opens the window.  --cli ...: command line.  --selftest-gui: build the window and exit."""
import sys


def run() -> int:
    if len(sys.argv) > 1 and sys.argv[1] == "--cli":
        from slitscan import cli
        return cli.main(sys.argv[2:])
    if len(sys.argv) > 1 and sys.argv[1] == "--selftest-gui":
        from slitscan import gui
        return gui.main(selftest=True)
    from slitscan import gui
    return gui.main()


if __name__ == "__main__":
    sys.exit(run())
