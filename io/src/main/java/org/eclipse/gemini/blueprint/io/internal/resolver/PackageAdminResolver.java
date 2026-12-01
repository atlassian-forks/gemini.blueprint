/******************************************************************************
 * Copyright (c) 2006, 2010 VMware Inc.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v1.0
 * and Apache License v2.0 which accompanies this distribution. 
 * The Eclipse Public License is available at 
 * http://www.eclipse.org/legal/epl-v10.html and the Apache License v2.0
 * is available at http://www.opensource.org/licenses/apache2.0.php.
 * You may elect to redistribute this code under either of these licenses. 
 * 
 * Contributors:
 *   VMware Inc.
 *****************************************************************************/

package org.eclipse.gemini.blueprint.io.internal.resolver;

import java.security.AccessController;
import java.security.PrivilegedAction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.eclipse.gemini.blueprint.io.internal.OsgiHeaderUtils;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.wiring.BundleCapability;
import org.osgi.framework.wiring.BundleRevision;
import org.osgi.framework.wiring.BundleWire;
import org.osgi.framework.wiring.BundleWiring;
import org.osgi.service.packageadmin.ExportedPackage;
import org.osgi.service.packageadmin.PackageAdmin;
import org.springframework.util.Assert;
import org.springframework.util.ObjectUtils;

/**
 * Dependency resolver based on the wiring of the bundle, with the OSGi {@link PackageAdmin} service as a fallback.
 *
 * <p/>
 * The bundles a bundle imports from are read from its own {@link BundleWiring}. Bundles that are not resolved, and all
 * bundles when the system property {@value #USE_PACKAGE_ADMIN_PROPERTY} is set to true, are analyzed through
 * PackageAdmin instead, which inspects every exported package of every bundle in the framework.
 *
 * <p/>
 * This implementation does consider required bundles.
 *
 * @author Costin Leau
 *
 */
public class PackageAdminResolver implements DependencyResolver {

	/**
	 * System property restoring the PackageAdmin based lookup for all bundles.
	 */
	public static final String USE_PACKAGE_ADMIN_PROPERTY = "org.eclipse.gemini.blueprint.io.importedBundles.usePackageAdmin";

	private static final boolean USE_PACKAGE_ADMIN = Boolean.getBoolean(USE_PACKAGE_ADMIN_PROPERTY);

	/** logger */
	private static final Log log = LogFactory.getLog(PackageAdminResolver.class);

	private final BundleContext bundleContext;


	public PackageAdminResolver(BundleContext bundleContext) {
		Assert.notNull(bundleContext, "required field");
		this.bundleContext = bundleContext;
	}

	public ImportedBundle[] getImportedBundles(Bundle bundle) {
		boolean trace = log.isTraceEnabled();

		PackageAdmin pa = getPackageAdmin();

		// create map with bundles as keys and a list of packages as value
		Map<Bundle, List<String>> importedBundles = new LinkedHashMap<Bundle, List<String>>(8);

		// 1. consider required bundles first

		// see if there are required bundle(s) defined
		String[] entries = OsgiHeaderUtils.getRequireBundle(bundle);

		// 1. if so, locate the bundles
		for (int i = 0; i < entries.length; i++) {
			String[] parsed = OsgiHeaderUtils.parseRequiredBundleString(entries[i]);
			// trim the strings just to be on the safe side (some implementations allows whitespaces, some don't)
			String symName = parsed[0].trim();
			String versionRange = parsed[1].trim();
			Bundle[] foundBundles = pa.getBundles(symName, versionRange);

			if (!ObjectUtils.isEmpty(foundBundles)) {
				Bundle requiredBundle = foundBundles[0];

				// find exported packages
				ExportedPackage[] exportedPackages = pa.getExportedPackages(requiredBundle);
				if (exportedPackages != null)
					addExportedPackages(importedBundles, requiredBundle, exportedPackages);
			}
			else {
				if (trace) {
					log.trace("Cannot find required bundle " + symName + "|" + versionRange);
				}
			}
		}

		// 2. determine imported bundles
		if (USE_PACKAGE_ADMIN || !addImportedBundlesFromWiring(bundle, importedBundles)) {
			addImportedBundlesFromPackageAdmin(pa, bundle, importedBundles);
		}

		List<ImportedBundle> importedBundlesList = new ArrayList<ImportedBundle>(importedBundles.size());

		for (Map.Entry<Bundle, List<String>> entry : importedBundles.entrySet()) {
			Bundle importedBundle = entry.getKey();
			List<String> packages = entry.getValue();
			importedBundlesList.add(new ImportedBundle(importedBundle,
				(String[]) packages.toArray(new String[packages.size()])));
		}

		return (ImportedBundle[]) importedBundlesList.toArray(new ImportedBundle[importedBundlesList.size()]);
	}

	/**
	 * Determines the imported bundles from the wires of the given bundle. The framework records, for every resolved
	 * bundle, which exporter provides each package it imports, so there is no need to ask every exporter who its
	 * importers are.
	 *
	 * <p/>
	 * The result matches {@link #addImportedBundlesFromPackageAdmin}: exporters are ordered by bundle id, packages by
	 * the order in which the exporter declares them, a required bundle contributes all the packages it exports, and
	 * uninstalled exporters are left out.
	 *
	 * @return false if the bundle has no wiring in use (it is not resolved), in which case nothing was added
	 */
	private boolean addImportedBundlesFromWiring(Bundle bundle, Map<Bundle, List<String>> importedBundles) {
		BundleWiring wiring = bundle.adapt(BundleWiring.class);
		List<BundleWire> packageWires = (wiring == null ? null : wiring.getRequiredWires(BundleRevision.PACKAGE_NAMESPACE));
		List<BundleWire> bundleWires = (wiring == null ? null : wiring.getRequiredWires(BundleRevision.BUNDLE_NAMESPACE));
		if (packageWires == null || bundleWires == null) {
			return false;
		}

		Map<Bundle, Set<String>> packagesByExporter = new TreeMap<Bundle, Set<String>>(
			Comparator.comparingLong(Bundle::getBundleId));
		Map<Bundle, BundleWiring> wiringByExporter = new HashMap<Bundle, BundleWiring>();

		for (BundleWire wire : packageWires) {
			Bundle exporter = wire.getProvider().getBundle();
			packagesByExporter.computeIfAbsent(exporter, k -> new HashSet<String>()).add(getPackageName(wire.getCapability()));
			wiringByExporter.put(exporter, wire.getProviderWiring());
		}

		// a bundle requiring another one (Require-Bundle) is reported by PackageAdmin as an importer of every
		// package of the required bundle
		for (BundleWire wire : bundleWires) {
			Bundle exporter = wire.getProvider().getBundle();
			Set<String> packages = packagesByExporter.computeIfAbsent(exporter, k -> new HashSet<String>());
			for (BundleCapability capability : getPackageCapabilities(wire.getProviderWiring())) {
				packages.add(getPackageName(capability));
			}
			wiringByExporter.put(exporter, wire.getProviderWiring());
		}

		for (Map.Entry<Bundle, Set<String>> entry : packagesByExporter.entrySet()) {
			Bundle exporter = entry.getKey();
			// required bundles were already added, and PackageAdmin only ever returned installed bundles
			if (importedBundles.containsKey(exporter) || exporter.getState() == Bundle.UNINSTALLED) {
				continue;
			}
			List<String> packages = inDeclarationOrder(entry.getValue(), wiringByExporter.get(exporter));
			if (!packages.isEmpty()) {
				importedBundles.put(exporter, packages);
			}
		}
		return true;
	}

	private List<String> inDeclarationOrder(Set<String> packages, BundleWiring exporterWiring) {
		List<String> ordered = new ArrayList<String>(packages.size());
		Set<String> remaining = new HashSet<String>(packages);
		for (BundleCapability capability : getPackageCapabilities(exporterWiring)) {
			String name = getPackageName(capability);
			if (remaining.remove(name)) {
				ordered.add(name);
			}
		}
		// packages of an exporter whose wiring is no longer in use
		List<String> rest = new ArrayList<String>(remaining);
		Collections.sort(rest);
		ordered.addAll(rest);
		return ordered;
	}

	private List<BundleCapability> getPackageCapabilities(BundleWiring wiring) {
		List<BundleCapability> capabilities = (wiring == null ? null : wiring.getCapabilities(BundleRevision.PACKAGE_NAMESPACE));
		return (capabilities == null ? Collections.<BundleCapability> emptyList() : capabilities);
	}

	private String getPackageName(BundleCapability capability) {
		return (String) capability.getAttributes().get(BundleRevision.PACKAGE_NAMESPACE);
	}

	/**
	 * Determines the imported bundles by asking every bundle in the framework which bundles import each of its
	 * exported packages. Slow with many bundles, as each question takes a framework-wide lock in Felix; used for
	 * bundles without a wiring and when {@link #USE_PACKAGE_ADMIN_PROPERTY} is set.
	 */
	private void addImportedBundlesFromPackageAdmin(PackageAdmin pa, Bundle bundle, Map<Bundle, List<String>> importedBundles) {
		Bundle[] bundles = bundleContext.getBundles();

		for (int i = 0; i < bundles.length; i++) {
			Bundle analyzedBundle = bundles[i];
			// if the bundle is already included (it's a required one), there's no need to look at it again
			if (!importedBundles.containsKey(analyzedBundle)) {
				ExportedPackage[] epa = pa.getExportedPackages(analyzedBundle);
				if (epa != null)
					for (int j = 0; j < epa.length; j++) {
						ExportedPackage exportedPackage = epa[j];
						Bundle[] importingBundles = exportedPackage.getImportingBundles();
						if (importingBundles != null)
							for (int k = 0; k < importingBundles.length; k++) {
								if (bundle.equals(importingBundles[k])) {
									addImportedBundle(importedBundles, exportedPackage);
								}
							}
					}
			}
		}
	}

	/**
	 * Adds the imported bundle to the map of packages.
	 * 
	 * @param map
	 * @param bundle
	 * @param packageName
	 */
	private void addImportedBundle(Map<Bundle, List<String>> map, ExportedPackage expPackage) {
		Bundle bnd = expPackage.getExportingBundle();
		List<String> packages = map.get(bnd);
		if (packages == null) {
			packages = new ArrayList<String>(4);
			map.put(bnd, packages);
		}
		packages.add(new String(expPackage.getName()));
	}

	/**
	 * Adds the bundle exporting the given packages which are then imported by
	 * the owning bundle. This applies to special imports (such as
	 * Require-Bundle).
	 * 
	 * @param map
	 * @param bundle
	 * @param pkgs
	 */
	private void addExportedPackages(Map<Bundle, List<String>> map, Bundle bundle, ExportedPackage[] pkgs) {
		List<String> packages = map.get(bundle);
		if (packages == null) {
			packages = new ArrayList<String>(pkgs.length);
			map.put(bundle, packages);
		}
		for (int i = 0; i < pkgs.length; i++) {
			packages.add(pkgs[i].getName());
		}
	}

	private PackageAdmin getPackageAdmin() {

		return AccessController.doPrivileged(new PrivilegedAction<PackageAdmin>() {

			public PackageAdmin run() {
				ServiceReference ref = bundleContext.getServiceReference(PackageAdmin.class.getName());
				if (ref == null)
					throw new IllegalStateException(PackageAdmin.class.getName() + " service is required");
				// don't do any proxying since PackageAdmin is normally a framework service
				// we can assume for now that it will always be available
				return (PackageAdmin) bundleContext.getService(ref);
			}
		});
	}
}