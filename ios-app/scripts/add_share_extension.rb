# Adds the share extension target to the project `expo prebuild` generated.
# Run from ios-app/ after prebuild and before `pod install`.
require 'xcodeproj'

path = Dir['ios/*.xcodeproj'].reject { |p| p.include?('Pods') }.first or abort 'run expo prebuild first'
project = Xcodeproj::Project.open(path)
abort 'already added' if project.targets.any? { |t| t.name == 'PakmanShare' }
app = project.targets.find { |t| t.product_type == 'com.apple.product-type.application' }
deployment = app.build_configurations.first.resolve_build_setting('IPHONEOS_DEPLOYMENT_TARGET') || '16.4'

ext = project.new_target(:app_extension, 'PakmanShare', :ios, deployment, nil, :swift)
group = project.main_group.new_group('PakmanShare', '../share-extension')
ext.add_file_references([group.new_file('ShareViewController.swift')])
group.new_file('Info.plist')

ext.build_configurations.each do |c|
  c.build_settings.merge!(
    'PRODUCT_NAME' => 'PakmanShare',
    'PRODUCT_BUNDLE_IDENTIFIER' => 'com.chiking.pakman.share',
    'INFOPLIST_FILE' => '../share-extension/Info.plist',
    'GENERATE_INFOPLIST_FILE' => 'NO',
    'SWIFT_VERSION' => '5.0',
    'IPHONEOS_DEPLOYMENT_TARGET' => deployment,
    'TARGETED_DEVICE_FAMILY' => '1,2',
    'SKIP_INSTALL' => 'YES',
    # The host app is opened through UIApplication, found up the responder chain.
    'APPLICATION_EXTENSION_API_ONLY' => 'NO'
  )
end

app.add_dependency(ext)
embed = app.new_copy_files_build_phase('Embed App Extensions')
embed.symbol_dst_subfolder_spec = :plug_ins
embed.add_file_reference(ext.product_reference).settings = { 'ATTRIBUTES' => ['RemoveHeadersOnCopy'] }
# After resources but before the script phases, which would otherwise form a build cycle.
app.build_phases.move(embed, app.build_phases.index(app.resources_build_phase) + 1)
project.save
puts "added PakmanShare to #{path} (iOS #{deployment})"
