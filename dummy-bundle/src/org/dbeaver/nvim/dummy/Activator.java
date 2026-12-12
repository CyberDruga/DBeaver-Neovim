// M1a smoke-test bundle: proves that a bundle injected by the flake
// (bundles.info patching) is loaded and started by DBeaver's Equinox.
// Its Activator prints a line at startup, visible with `dbeaver -consoleLog`.
package org.dbeaver.nvim.dummy;

import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;

public class Activator implements BundleActivator {

    @Override
    public void start(BundleContext context) {
        System.out.println("[DBeaver-Neovim] dummy bundle STARTED - injection works");
    }

    @Override
    public void stop(BundleContext context) {
        System.out.println("[DBeaver-Neovim] dummy bundle stopped");
    }
}
