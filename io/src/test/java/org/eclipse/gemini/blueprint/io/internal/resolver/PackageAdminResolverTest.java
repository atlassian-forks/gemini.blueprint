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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.mockito.Matchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;

import org.junit.Before;
import org.junit.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.wiring.BundleCapability;
import org.osgi.framework.wiring.BundleRevision;
import org.osgi.framework.wiring.BundleWire;
import org.osgi.framework.wiring.BundleWiring;
import org.osgi.service.packageadmin.ExportedPackage;
import org.osgi.service.packageadmin.PackageAdmin;

public class PackageAdminResolverTest {

	private BundleContext bundleContext;
	private PackageAdmin packageAdmin;
	private Bundle importer;
	private BundleWiring importerWiring;
	private List<BundleWire> packageWires;
	private List<BundleWire> bundleWires;
	private PackageAdminResolver resolver;

	@Before
	public void setUp() {
		bundleContext = mock(BundleContext.class);
		packageAdmin = mock(PackageAdmin.class);
		ServiceReference reference = mock(ServiceReference.class);
		when(bundleContext.getServiceReference(PackageAdmin.class.getName())).thenReturn(reference);
		when(bundleContext.getService(reference)).thenReturn(packageAdmin);

		importer = bundle(10);
		importerWiring = mock(BundleWiring.class);
		packageWires = new ArrayList<BundleWire>();
		bundleWires = new ArrayList<BundleWire>();
		when(importer.adapt(BundleWiring.class)).thenReturn(importerWiring);
		when(importerWiring.getRequiredWires(BundleRevision.PACKAGE_NAMESPACE)).thenReturn(packageWires);
		when(importerWiring.getRequiredWires(BundleRevision.BUNDLE_NAMESPACE)).thenReturn(bundleWires);

		resolver = new PackageAdminResolver(bundleContext);
	}

	@Test
	public void importedBundlesAreReadFromPackageWires() {
		Bundle exporter = bundle(5);
		BundleWiring exporterWiring = wiringExporting("a.first", "a.second", "a.unused");
		packageWires.add(packageWire(exporter, exporterWiring, "a.second"));
		packageWires.add(packageWire(exporter, exporterWiring, "a.first"));

		ImportedBundle[] imported = resolver.getImportedBundles(importer);

		assertEquals(1, imported.length);
		assertSame(exporter, imported[0].getBundle());
		assertArrayEquals(new String[] { "a.first", "a.second" }, imported[0].getImportedPackages());
		verify(packageAdmin, never()).getExportedPackages(any(Bundle.class));
		verify(bundleContext, never()).getBundles();
	}

	@Test
	public void exportersAreOrderedByBundleId() {
		Bundle later = bundle(7);
		Bundle earlier = bundle(3);
		packageWires.add(packageWire(later, wiringExporting("later.pkg"), "later.pkg"));
		packageWires.add(packageWire(earlier, wiringExporting("earlier.pkg"), "earlier.pkg"));

		ImportedBundle[] imported = resolver.getImportedBundles(importer);

		assertEquals(2, imported.length);
		assertSame(earlier, imported[0].getBundle());
		assertSame(later, imported[1].getBundle());
	}

	@Test
	public void packageExportedTwiceIsListedOnce() {
		Bundle exporter = bundle(0);
		BundleWiring exporterWiring = wiringExporting("host.pkg", "host.pkg", "host.other");
		packageWires.add(packageWire(exporter, exporterWiring, "host.pkg"));
		packageWires.add(packageWire(exporter, exporterWiring, "host.other"));

		ImportedBundle[] imported = resolver.getImportedBundles(importer);

		assertArrayEquals(new String[] { "host.pkg", "host.other" }, imported[0].getImportedPackages());
	}

	@Test
	public void requiredBundleWireContributesEveryPackageOfTheProvider() {
		Bundle required = bundle(4);
		BundleWiring requiredWiring = wiringExporting("req.api", "req.internal");
		bundleWires.add(wire(required, requiredWiring, null));
		packageWires.add(packageWire(required, requiredWiring, "req.api"));

		ImportedBundle[] imported = resolver.getImportedBundles(importer);

		assertEquals(1, imported.length);
		assertSame(required, imported[0].getBundle());
		assertArrayEquals(new String[] { "req.api", "req.internal" }, imported[0].getImportedPackages());
	}

	@Test
	public void requiredBundleWithoutPackagesIsLeftOut() {
		bundleWires.add(wire(bundle(4), wiringExporting(), null));

		assertEquals(0, resolver.getImportedBundles(importer).length);
	}

	@Test
	public void uninstalledExporterIsLeftOut() {
		Bundle gone = bundle(6);
		when(gone.getState()).thenReturn(Bundle.UNINSTALLED);
		packageWires.add(packageWire(gone, wiringExporting("gone.pkg"), "gone.pkg"));

		assertEquals(0, resolver.getImportedBundles(importer).length);
	}

	@Test
	public void packagesOfAnExporterWhoseWiringIsNoLongerInUseAreKept() {
		Bundle exporter = bundle(8);
		BundleWiring staleWiring = mock(BundleWiring.class);
		when(staleWiring.getCapabilities(BundleRevision.PACKAGE_NAMESPACE)).thenReturn(null);
		packageWires.add(packageWire(exporter, staleWiring, "stale.b"));
		packageWires.add(packageWire(exporter, staleWiring, "stale.a"));

		ImportedBundle[] imported = resolver.getImportedBundles(importer);

		assertArrayEquals(new String[] { "stale.a", "stale.b" }, imported[0].getImportedPackages());
	}

	@Test
	public void unresolvedBundleFallsBackToPackageAdmin() {
		when(importer.adapt(BundleWiring.class)).thenReturn(null);
		Bundle exporter = bundle(5);
		when(bundleContext.getBundles()).thenReturn(new Bundle[] { exporter, importer });
		ExportedPackage imported = exportedPackage(exporter, "pa.pkg", importer);
		ExportedPackage notImported = exportedPackage(exporter, "pa.other", bundle(11));
		when(packageAdmin.getExportedPackages(exporter)).thenReturn(new ExportedPackage[] { imported, notImported });

		ImportedBundle[] result = resolver.getImportedBundles(importer);

		assertEquals(1, result.length);
		assertSame(exporter, result[0].getBundle());
		assertArrayEquals(new String[] { "pa.pkg" }, result[0].getImportedPackages());
	}

	@Test
	public void wiringNotInUseFallsBackToPackageAdmin() {
		when(importerWiring.getRequiredWires(BundleRevision.PACKAGE_NAMESPACE)).thenReturn(null);
		when(importerWiring.getRequiredWires(BundleRevision.BUNDLE_NAMESPACE)).thenReturn(null);
		when(bundleContext.getBundles()).thenReturn(new Bundle[0]);

		assertEquals(0, resolver.getImportedBundles(importer).length);
		verify(bundleContext).getBundles();
	}

	private static Bundle bundle(long id) {
		Bundle bundle = mock(Bundle.class);
		when(bundle.getBundleId()).thenReturn(id);
		when(bundle.getState()).thenReturn(Bundle.ACTIVE);
		when(bundle.getHeaders()).thenReturn(new Hashtable<String, String>());
		return bundle;
	}

	private static BundleWiring wiringExporting(String... packages) {
		List<BundleCapability> capabilities = new ArrayList<BundleCapability>();
		for (String name : packages) {
			capabilities.add(packageCapability(name));
		}
		BundleWiring wiring = mock(BundleWiring.class);
		when(wiring.getCapabilities(BundleRevision.PACKAGE_NAMESPACE)).thenReturn(capabilities);
		return wiring;
	}

	private static BundleCapability packageCapability(String name) {
		BundleCapability capability = mock(BundleCapability.class);
		when(capability.getAttributes()).thenReturn(
			Collections.<String, Object> singletonMap(BundleRevision.PACKAGE_NAMESPACE, name));
		return capability;
	}

	private static BundleWire packageWire(Bundle exporter, BundleWiring exporterWiring, String packageName) {
		return wire(exporter, exporterWiring, packageCapability(packageName));
	}

	private static BundleWire wire(Bundle provider, BundleWiring providerWiring, BundleCapability capability) {
		BundleRevision revision = mock(BundleRevision.class);
		when(revision.getBundle()).thenReturn(provider);
		BundleWire wire = mock(BundleWire.class);
		when(wire.getProvider()).thenReturn(revision);
		when(wire.getProviderWiring()).thenReturn(providerWiring);
		when(wire.getCapability()).thenReturn(capability);
		return wire;
	}

	private static ExportedPackage exportedPackage(Bundle exporter, String name, Bundle... importers) {
		ExportedPackage exported = mock(ExportedPackage.class);
		when(exported.getExportingBundle()).thenReturn(exporter);
		when(exported.getName()).thenReturn(name);
		when(exported.getImportingBundles()).thenReturn(Arrays.copyOf(importers, importers.length));
		return exported;
	}
}
