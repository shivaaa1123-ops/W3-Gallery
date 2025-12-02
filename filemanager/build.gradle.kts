@file:Suppress("DSL_SCOPE_VIOLATION")

plugins {
    id("com.android.library")
    kotlin("android")
    alias(libs.plugins.detekt)
}

android {
    namespace = "org.fossify.filemanager"
    compileSdk = 34

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        androidResources = true   // ← IMPORTANT
    }

    packaging {
        resources.excludes.add("META-INF/LICENSE*")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        disable += "ResourceName"
    }
}
/*
dependencies {

    implementation(libs.fossify.commons) {
        exclude(group = "com.alexvasilkov")
        exclude(group = "com.github.Stericson")
        exclude(group = "com.github.naveensingh")
    }
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.swiperefreshlayout)

    implementation("com.github.Stericson:RootTools:965c154e20")
    implementation("com.github.Stericson:RootShell:bc7e5d398e")
    implementation("me.grantland:autofittextview:0.2.1")
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    implementation("com.alexvasilkov:gesture-views:2.8.3")
    implementation(libs.gestureviews)

    detektPlugins(libs.compose.detekt)
}

dependencies {
    implementation(libs.fossify.commons) {
        exclude(group = "com.alexvasilkov")
        exclude(group = "com.github.Stericson")
        exclude(group = "com.github.naveensingh")
    }
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.swiperefreshlayout)
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    implementation("com.github.Stericson:RootTools:965c154e20")
    implementation("me.grantland:autofittextview:0.2.1")
    implementation("com.github.Stericson:RootShell:bc7e5d398e")
    implementation("com.alexvasilkov:gesture-views:2.8.3")
    implementation("me.grantland:autofittextview:0.2.1")


}
*/


dependencies {implementation(libs.fossify.commons) {
    //exclude(group = "com.alexvasilkov")
    //exclude(group = "com.github.Stericson")
    //exclude(group = "com.github.naveensingh")

}
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.swiperefreshlayout)
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    implementation("com.github.Stericson:RootTools:965c154e20")
    implementation("me.grantland:autofittextview:0.2.1")
    implementation("com.github.Stericson:RootShell:bc7e5d398e")
    //implementation("com.github.naveensingh:rtl-viewpager:2.0.2")
    //implementation("com.github.naveensingh:rtl-viewpager:1.1.2")
    // Corrected dependency
   // implementation(libs.gestureviews)

    implementation("com.alexvasilkov:gesture-views:2.8.3")

    // The other autofittextview is a duplicate, you can remove it.
    // implementation("me.grantland:autofittextview:0.2.1")

}
configurations.all {
    //exclude(group = "com.github.Stericson", module = "RootShell")
    //exclude(group = "com.github.Stericson", module = "RootTools")
}

