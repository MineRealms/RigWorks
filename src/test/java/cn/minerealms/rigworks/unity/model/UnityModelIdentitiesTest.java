package cn.minerealms.rigworks.unity.model;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class UnityModelIdentitiesTest {
    @Test void standardXxHash64Vectors() {
        assertEquals(0xef46db3751d8e999L, UnityModelIdentities.xxHash64(new byte[0]));
        assertEquals(0xd24ec4f1a98c6e5bL, UnityModelIdentities.xxHash64("a".getBytes(StandardCharsets.UTF_8)));
        assertEquals(0x44bc2cf5ad770999L, UnityModelIdentities.xxHash64("abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void actualUnity6000ModelImporterOracleIdsPreserveNegativeLongValues() {
        assertEquals(919132149155446097L, UnityModelIdentities.gameObject(""));
        assertEquals(-8679921383154817045L, UnityModelIdentities.transform(""));
        assertEquals(5866666021909216657L, UnityModelIdentities.component("", "Animator"));
        assertEquals(7036213049465896255L, UnityModelIdentities.gameObject("Armature"));
        assertEquals(8879528566716807029L, UnityModelIdentities.transform("Armature"));
        assertEquals(-3185808549323903728L, UnityModelIdentities.gameObject("Armature/Center"));
        assertEquals(-6502183469854593843L, UnityModelIdentities.transform("Armature/Center"));
        assertEquals(2959467708922500008L, UnityModelIdentities.subAsset("Mesh", "Body"));
        assertEquals(-3178576508544696699L, UnityModelIdentities.subAsset("Mesh", "Hair"));
    }

    @Test void objectIdentityIncludesTypeAndFullHierarchyPath() {
        assertNotEquals(UnityModelIdentities.gameObject("Head"), UnityModelIdentities.transform("Head"));
        assertNotEquals(UnityModelIdentities.transform("Left/Hand"), UnityModelIdentities.transform("Right/Hand"));
        assertThrows(IllegalArgumentException.class, () -> UnityModelIdentities.gameObject("/Head"));
        assertThrows(IllegalArgumentException.class, () -> UnityModelIdentities.gameObject("Head/"));
        assertThrows(IllegalArgumentException.class, () -> UnityModelIdentities.transform("Head//Eye"));
        assertThrows(IllegalArgumentException.class, () -> UnityModelIdentities.subAsset("Mesh", "Head\0Body"));
    }
}
