// Optional media authoring tool. Run from the repository root; see README.md here.
const fs = require('node:fs/promises');
const path = require('node:path');
const sharp = require(process.argv[2] ? path.resolve(process.argv[2]) : 'sharp');

async function main() {
    const source = __dirname;
    const steps = ['01.svg', '02.svg', '03.svg', '04.svg', '05.svg'];
    const frames = [];
    let width;
    let height;
    for (const step of steps) {
        const {data, info} = await sharp(path.join(source, 'recovery-steps', step))
            .flatten({background: '#0b1220'}).ensureAlpha().raw().toBuffer({resolveWithObject: true});
        width ??= info.width;
        height ??= info.height;
        if (info.width !== width || info.height !== height || info.channels !== 4) {
            throw new Error(`Inconsistent frame dimensions: ${step}`);
        }
        frames.push(data);
    }
    const gif = path.join(source, 'recovery-demo.gif');
    await sharp(Buffer.concat(frames), {
        raw: {width, height: height * frames.length, channels: 4, pageHeight: height},
    }).gif({loop: 0, delay: [3500, 3500, 3500, 3500, 6500], colours: 128, dither: 0}).toFile(gif);
    const png = path.join(source, 'recovery-demo.png');
    await sharp(path.join(source, 'recovery-demo.svg')).png().toFile(png);
    const metadata = await sharp(gif, {animated: true}).metadata();
    if (metadata.pages !== steps.length || metadata.pageHeight !== height || metadata.loop !== 0) {
        throw new Error('GIF export did not preserve every storyboard frame and continuous looping');
    }
    for (const file of [gif, png]) {
        console.log(`${path.basename(file)}: ${(await fs.stat(file)).size} bytes`);
    }
    console.log(`GIF: ${metadata.pages} frames, ${metadata.delay.join('/')} ms; loops continuously`);
}

main().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
